package com.glqyu.storeit;

import com.glqyu.storeit.config.AppProperties;
import com.glqyu.storeit.mapper.SessionMapper;
import com.glqyu.storeit.mapper.UserMapper;
import com.glqyu.storeit.model.User;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.crypto.bcrypt.BCrypt;

import java.time.Instant;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

@SpringBootApplication
@EnableScheduling
public class StoreitApplication {

	private static final Logger log = LoggerFactory.getLogger(StoreitApplication.class);

	// Ensure required runtime directories (e.g., for SQLite DB) exist before Spring initializes the DataSource
	static {
		try {
			Files.createDirectories(Paths.get("data"));
		} catch (Exception ignored) { }
	}

	public static void main(String[] args) {
		SpringApplication.run(StoreitApplication.class, args);
	}

	@Bean
	ApplicationRunner init(UserMapper userMapper, SessionMapper sessionMapper, AppProperties props) {
		return new ApplicationRunner() {
			@Override
			public void run(ApplicationArguments args) throws Exception {
				// 1) Generate external config templates on first run (won't affect current process config)
				try {
					Path cfgDir = Paths.get("config");
					Files.createDirectories(cfgDir);
					copyIfMissing("config/application.yml", "config/application.yml.example");
					copyIfMissing("config/admin.yml", "config/admin.yml.example");
				} catch (Exception e) {
					log.warn("Failed to prepare external config templates: {}", e.toString());
				}

				User existing = userMapper.findByUsername(props.getDefaultAdmin().getUsername()).orElse(null);
				if (existing != null && (existing.getRole() == null || existing.getRole().isBlank())) {
					userMapper.updateRole(existing.getUsername(), "ADMIN");
					existing.setRole("ADMIN");
				}
				boolean hasAdminInDb = userMapper.countAdmins() > 0 || existing != null;

				if (!hasAdminInDb) {
					if (props.isBuiltInDefaultAdmin()) {
						log.warn("仍在使用内置默认管理员口令 {} / {}。请在 config/admin.yml 中修改后再暴露到公网。",
								AppProperties.BUILTIN_ADMIN_USERNAME, AppProperties.BUILTIN_ADMIN_PASSWORD);
						if (props.isRequireCustomAdmin()) {
							throw new IllegalStateException("app.require-custom-admin=true，但默认管理员仍是内置口令");
						}
					}
					User u = new User();
					u.setUsername(props.getDefaultAdmin().getUsername());
					u.setPasswordHash(BCrypt.hashpw(props.getDefaultAdmin().getPassword(), BCrypt.gensalt()));
					u.setCreatedAt(Instant.now().getEpochSecond());
					u.setRole("ADMIN");
					u.setStorageQuota(0L); // 0 = 不限额
					userMapper.insert(u);
				} else {
					// SQLite 中已存在管理员数据时，忽略 admin.yml 中的密码配置，保留数据库中的真实密码哈希
					User builtinAdmin = userMapper.findByUsername(AppProperties.BUILTIN_ADMIN_USERNAME).orElse(null);
					if (builtinAdmin != null
							&& BCrypt.checkpw(AppProperties.BUILTIN_ADMIN_PASSWORD, builtinAdmin.getPasswordHash())) {
						log.warn("检测到数据库中管理员 {} 仍在使用内置默认口令 {}，请在 Web 端或管理员控制台及时修改。",
								AppProperties.BUILTIN_ADMIN_USERNAME, AppProperties.BUILTIN_ADMIN_PASSWORD);
						if (props.isRequireCustomAdmin()) {
							throw new IllegalStateException("app.require-custom-admin=true，但数据库中默认管理员仍是内置口令");
						}
					}
				}
				// cleanup expired sessions
				sessionMapper.deleteExpired(Instant.now().getEpochSecond());
			}
		};
	}

	private void copyIfMissing(String targetPathStr, String classpathExample) {
		try {
			Path target = Paths.get(targetPathStr);
			if (Files.exists(target)) return;
			ClassPathResource res = new ClassPathResource(classpathExample);
			if (!res.exists()) {
				log.debug("Classpath example not found: {}", classpathExample);
				return;
			}
			try (InputStream in = res.getInputStream()) {
				Files.createDirectories(target.getParent());
				Files.copy(in, target);
				log.info("Created example config: {} (edit and restart to apply)", targetPathStr);
			}
		} catch (Exception e) {
			log.warn("Failed to create example config {}: {}", targetPathStr, e.toString());
		}
	}
}
