package com.glqyu.storeit;

import com.glqyu.storeit.mapper.FileMetadataMapper;
import com.glqyu.storeit.mapper.InviteCodeMapper;
import com.glqyu.storeit.model.InviteCode;
import com.glqyu.storeit.service.AdminUserService;
import com.glqyu.storeit.service.FileService;
import com.glqyu.storeit.service.LoginThrottle;
import com.glqyu.storeit.util.ClientIpResolver;
import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
class AuditFixesBehaviorTest {

    private static final Path TEMP_ROOT = createTempRoot();

    @Autowired MockMvc mockMvc;
    @Autowired FileMetadataMapper metaMapper;
    @Autowired InviteCodeMapper inviteCodeMapper;
    @Autowired AdminUserService adminUserService;
    @Autowired LoginThrottle loginThrottle;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + TEMP_ROOT.resolve("test.db").toAbsolutePath());
        registry.add("app.storage-root", () -> TEMP_ROOT.resolve("storage").toAbsolutePath().toString());
        registry.add("app.default-admin.username", () -> "admin");
        registry.add("app.default-admin.password", () -> "test-password");
        registry.add("server.ssl.enabled", () -> "false");
        registry.add("app.ssl-enabled", () -> "false");
    }

    @Test
    void existingAdminPasswordInSqliteIsNotOverwrittenOnRestart() throws Exception {
        Path root = Files.createTempDirectory("storeit-admin-persist-");
        String dbUrl = "jdbc:sqlite:" + root.resolve("test.db").toAbsolutePath();
        String storageRoot = root.resolve("storage").toAbsolutePath().toString();

        try (ConfigurableApplicationContext ctx1 = SpringApplication.run(StoreitApplication.class,
                "--spring.datasource.url=" + dbUrl,
                "--app.storage-root=" + storageRoot,
                "--app.default-admin.username=admin",
                "--app.default-admin.password=initial-admin-pass",
                "--server.ssl.enabled=false",
                "--server.port=0",
                "--spring.main.banner-mode=off")) {
            ctx1.getBean(AdminUserService.class).resetPassword("admin", "changed-in-db-pass", false);
        }

        // Restart with a different admin.yml password: SQLite already has admin data, so config password must be ignored
        try (ConfigurableApplicationContext ctx2 = SpringApplication.run(StoreitApplication.class,
                "--spring.datasource.url=" + dbUrl,
                "--app.storage-root=" + storageRoot,
                "--app.default-admin.username=admin",
                "--app.default-admin.password=authorized_users",
                "--server.ssl.enabled=false",
                "--server.port=0",
                "--spring.main.banner-mode=off")) {
            var auth = ctx2.getBean(com.glqyu.storeit.service.AuthService.class);
            var admin = auth.findUser("admin").orElseThrow();
            assertThat(auth.checkPassword(admin, "changed-in-db-pass")).isTrue();
            assertThat(auth.checkPassword(admin, "authorized_users")).isFalse();
        }
    }

    @Test
    void sharePasswordThrottleLocksAfterThreeWrongAttemptsAndIgnoresEmptyPrompt() throws Exception {
        Cookie admin = login("admin", "test-password");
        mockMvc.perform(multipart("/api/upload")
                        .file(new MockMultipartFile("file", "secret-doc.txt", "text/plain", "top-secret".getBytes(StandardCharsets.UTF_8)))
                        .cookie(admin))
                .andExpect(status().isOk());

        MvcResult shareRes = mockMvc.perform(post("/api/share").cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"filePath\":\"secret-doc.txt\",\"expireHours\":24,\"accessPassword\":\"right99\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String token = JsonPath.read(shareRes.getResponse().getContentAsString(), "$.data.token");

        // Initial empty-password probe (to trigger password prompt) must not count toward rate limit
        mockMvc.perform(get("/api/fed/shares/" + token + "/manifest")).andExpect(status().isForbidden());
        mockMvc.perform(get("/d/" + token)).andExpect(status().isForbidden());

        // 3 wrong non-empty password attempts from same IP
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get("/api/fed/shares/" + token + "/manifest")
                            .header("X-StoreIt-Share-Password", "wrong-" + i))
                    .andExpect(status().isForbidden());
        }

        // 4th attempt (even with correct password) is locked for 30 minutes (429)
        mockMvc.perform(get("/api/fed/shares/" + token + "/manifest")
                        .header("X-StoreIt-Share-Password", "right99"))
                .andExpect(status().isTooManyRequests());
        mockMvc.perform(get("/d/" + token).param("password", "right99"))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void clientIpResolverAndThrottleEvictionWork() {
        MockHttpServletRequest publicReq = new MockHttpServletRequest();
        publicReq.setRemoteAddr("198.51.100.10");
        publicReq.addHeader("X-Forwarded-For", "203.0.113.99");
        assertThat(ClientIpResolver.resolve(publicReq)).isEqualTo("198.51.100.10");

        MockHttpServletRequest proxyReq = new MockHttpServletRequest();
        proxyReq.setRemoteAddr("127.0.0.1");
        proxyReq.addHeader("X-Forwarded-For", "203.0.113.55, 10.0.0.1");
        assertThat(ClientIpResolver.resolve(proxyReq)).isEqualTo("203.0.113.55");

        long now = Instant.now().getEpochSecond();
        loginThrottle.recordFailure("stale-ip\nstale-user", now - 7200);
        loginThrottle.purgeExpired(now);
        assertThat(loginThrottle.isBlocked("stale-ip\nstale-user", now)).isFalse();
    }

    @Test
    void sfspManifestAndContentHideOwnerPrivatePathsAndMaskUsername() throws Exception {
        Cookie admin = login("admin", "test-password");
        mockMvc.perform(post("/api/admin/users").cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice_owner\",\"password\":\"secretpass\",\"storageQuota\":0}"))
                .andExpect(status().isOk());
        Cookie alice = login("alice_owner", "secretpass");

        mockMvc.perform(post("/api/folder/create").cookie(alice)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"private/dept/project\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/file/create").cookie(alice)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"parentPath\":\"private/dept/project\",\"fileName\":\"spec.txt\",\"content\":\"hello\"}"))
                .andExpect(status().isOk());

        MvcResult shareRes = mockMvc.perform(post("/api/share").cookie(alice)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"filePath\":\"private/dept/project\",\"expireHours\":24,\"permission\":\"READ_WRITE\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String token = JsonPath.read(shareRes.getResponse().getContentAsString(), "$.data.token");

        mockMvc.perform(get("/api/fed/shares/" + token + "/manifest"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.filePath").doesNotExist())
                .andExpect(jsonPath("$.ownerUsername").value(not("alice_owner")))
                .andExpect(jsonPath("$.ownerUsername").value("a***r"));

        mockMvc.perform(get("/api/fed/shares/" + token + "/content").param("subPath", "spec.txt"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.path").value("spec.txt"));
    }

    @Test
    void chunkedUploadPreDeductsQuotaValidatesChunksAndReleasesOnCompleteOrCancel() throws Exception {
        Cookie admin = login("admin", "test-password");
        mockMvc.perform(post("/api/admin/users").cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"reserve-user\",\"password\":\"secretpass\",\"storageQuota\":15}"))
                .andExpect(status().isOk());
        Cookie user = login("reserve-user", "secretpass");

        // Init 10 bytes -> leaves 5 bytes available
        MvcResult init1 = mockMvc.perform(post("/api/upload/init").cookie(user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"first.bin\",\"fileSize\":10,\"directory\":\"\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String uploadId1 = JsonPath.read(init1.getResponse().getContentAsString(), "$.uploadId");

        // Second init of 10 bytes must fail because 10 + 10 > 15
        mockMvc.perform(post("/api/upload/init").cookie(user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"second.bin\",\"fileSize\":10,\"directory\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(FileService.QUOTA_EXCEEDED));

        // Invalid chunkIndex and oversized chunk must be rejected
        byte[] oversize = new byte[11];
        Arrays.fill(oversize, (byte) 'a');
        mockMvc.perform(multipart("/api/upload/chunk")
                        .file(new MockMultipartFile("chunk", "0.part", MediaType.APPLICATION_OCTET_STREAM_VALUE, oversize))
                        .param("uploadId", uploadId1)
                        .param("chunkIndex", "0")
                        .cookie(user))
                .andExpect(status().isBadRequest());
        mockMvc.perform(multipart("/api/upload/chunk")
                        .file(new MockMultipartFile("chunk", "1.part", MediaType.APPLICATION_OCTET_STREAM_VALUE, new byte[]{1}))
                        .param("uploadId", uploadId1)
                        .param("chunkIndex", "1")
                        .cookie(user))
                .andExpect(status().isBadRequest());

        // Valid 10-byte chunk & complete -> releases reservation so no double counting
        byte[] exact10 = new byte[10];
        Arrays.fill(exact10, (byte) 'z');
        mockMvc.perform(multipart("/api/upload/chunk")
                        .file(new MockMultipartFile("chunk", "0.part", MediaType.APPLICATION_OCTET_STREAM_VALUE, exact10))
                        .param("uploadId", uploadId1)
                        .param("chunkIndex", "0")
                        .cookie(user))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/upload/complete").cookie(user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"uploadId\":\"" + uploadId1 + "\"}"))
                .andExpect(status().isOk());

        // Remaining 5 bytes can now be initialized and canceled, freeing those 5 bytes again
        MvcResult init3 = mockMvc.perform(post("/api/upload/init").cookie(user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"third.bin\",\"fileSize\":5,\"directory\":\"\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String uploadId3 = JsonPath.read(init3.getResponse().getContentAsString(), "$.uploadId");
        mockMvc.perform(delete("/api/upload/" + uploadId3).cookie(user)).andExpect(status().isOk());

        mockMvc.perform(post("/api/upload/init").cookie(user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"fourth.bin\",\"fileSize\":5,\"directory\":\"\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void sqlLikeWildcardsInFolderNamesDoNotDeleteOrRenameSiblings() throws Exception {
        Cookie admin = login("admin", "test-password");
        mockMvc.perform(post("/api/admin/users").cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"like-user\",\"password\":\"secretpass\",\"storageQuota\":0}"))
                .andExpect(status().isOk());
        Cookie user = login("like-user", "secretpass");

        mockMvc.perform(post("/api/folder/create").cookie(user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"a_b\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/folder/create").cookie(user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"axb\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(multipart("/api/upload")
                        .file(new MockMultipartFile("file", "f1.txt", "text/plain", "1".getBytes(StandardCharsets.UTF_8)))
                        .param("directory", "a_b")
                        .cookie(user))
                .andExpect(status().isOk());
        mockMvc.perform(multipart("/api/upload")
                        .file(new MockMultipartFile("file", "keep.txt", "text/plain", "2".getBytes(StandardCharsets.UTF_8)))
                        .param("directory", "axb")
                        .cookie(user))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/favorites").cookie(user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"axb/keep.txt\"}"))
                .andExpect(status().isOk());

        // Delete a_b; axb and axb/keep.txt must stay completely intact
        mockMvc.perform(post("/api/file/delete").cookie(user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"a_b\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/files").param("path", "axb").cookie(user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].name").value("keep.txt"));
        mockMvc.perform(get("/api/favorites").cookie(user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].path").value("axb/keep.txt"));
    }

    @Test
    void invitedRegistrationRollsBackInviteUsageOnFailure() {
        long now = Instant.now().getEpochSecond();
        InviteCode invite = new InviteCode();
        invite.setCode("ST-TX-ROLLBACK");
        invite.setCreatedBy("admin");
        invite.setMaxUses(1);
        invite.setUsedCount(0);
        invite.setDefaultQuota(0L);
        invite.setExpiresAt(now + 3600);
        invite.setRevoked(false);
        invite.setNote("tx test");
        invite.setCreatedAt(now);
        inviteCodeMapper.insert(invite);

        // Invalid username triggers exception inside transactional registerWithInvite -> usedCount must roll back to 0
        assertThatThrownBy(() -> adminUserService.registerWithInvite("../baduser", "validpass123", invite.getId(), 0L, now))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(inviteCodeMapper.findByCode("ST-TX-ROLLBACK").orElseThrow().getUsedCount()).isZero();
    }

    @Test
    void rangeRequestsShareDownloadLeaseAndMissingDirectoryReturns404WithoutCreation() throws Exception {
        Cookie admin = login("admin", "test-password");
        byte[] payload = "0123456789ABCDEF".getBytes(StandardCharsets.UTF_8);
        mockMvc.perform(multipart("/api/upload")
                        .file(new MockMultipartFile("file", "range.bin", "application/octet-stream", payload))
                        .cookie(admin))
                .andExpect(status().isOk());

        MvcResult shareRes = mockMvc.perform(post("/api/share").cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"filePath\":\"range.bin\",\"expireHours\":24,\"maxDownloads\":1}"))
                .andExpect(status().isOk())
                .andReturn();
        String token = JsonPath.read(shareRes.getResponse().getContentAsString(), "$.data.token");

        // Multi-chunk Range download from same IP succeeds across multiple Range requests with maxDownloads=1
        mockMvc.perform(get("/d/" + token).header(HttpHeaders.RANGE, "bytes=0-3"))
                .andExpect(status().isPartialContent());
        mockMvc.perform(get("/d/" + token).header(HttpHeaders.RANGE, "bytes=4-7"))
                .andExpect(status().isPartialContent());
        // A second non-Range full download still gets rejected (404)
        mockMvc.perform(get("/d/" + token))
                .andExpect(status().isNotFound());

        // Missing folder returns 404 and is NOT created on disk
        mockMvc.perform(get("/api/files").param("path", "ghost-dir-404").cookie(admin))
                .andExpect(status().isNotFound());
        assertThat(Files.exists(TEMP_ROOT.resolve("storage").resolve("admin").resolve("ghost-dir-404"))).isFalse();
    }

    private Cookie login(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/login").param("username", username).param("password", password))
                .andExpect(status().isOk())
                .andReturn();
        return result.getResponse().getCookie("STOREIT_SESSION");
    }

    private static Path createTempRoot() {
        try {
            return Files.createTempDirectory("storeit-audit-");
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
