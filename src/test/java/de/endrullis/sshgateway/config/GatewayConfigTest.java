package de.endrullis.sshgateway.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GatewayConfigTest {
	private static final ObjectMapper OM = new ObjectMapper();

	@Test
	void testParseMultiServerMap() throws IOException {
		String json = """
				{
				  "servers": {
				    "web": {
				      "host": "web.example.org",
				      "port": 2222,
				      "user": "deploy"
				    },
				    "db": {
				      "host": "db.example.org",
				      "user": "postgres"
				    }
				  },
				  "defaultServer": "web",
				  "bridgePort": 52000
				}
				""";

		GatewayConfig cfg = OM.readValue(json, GatewayConfig.class);
		assertEquals(2, cfg.servers().size());
		assertTrue(cfg.servers().containsKey("web"));
		assertTrue(cfg.servers().containsKey("db"));
		assertEquals("web", cfg.defaultServer());
		assertEquals(52000, cfg.bridgePort());

		ServerConfig web = cfg.servers().get("web");
		assertEquals("web", web.name());
		assertEquals("web.example.org", web.host());
		assertEquals(2222, web.port());
		assertEquals("deploy", web.user());
		assertEquals(120, web.defaultTimeoutSeconds()); // default

		ServerConfig db = cfg.servers().get("db");
		assertEquals("db", db.name());
		assertEquals("db.example.org", db.host());
		assertEquals(22, db.port()); // default
		assertEquals("postgres", db.user());
	}

	@Test
	void testAsyncResponseSeconds() throws IOException {
		String servers = "\"servers\": {\"web\": {\"host\": \"web.example.org\", \"user\": \"deploy\"}}";
		assertEquals(GatewayConfig.DEFAULT_ASYNC_RESPONSE_SECONDS,
				OM.readValue("{" + servers + "}", GatewayConfig.class).asyncResponseSeconds());
		assertEquals(60, OM.readValue("{" + servers + ", \"asyncResponseSeconds\": 60}", GatewayConfig.class).asyncResponseSeconds());
		// 0 disables jobs
		assertEquals(0, OM.readValue("{" + servers + ", \"asyncResponseSeconds\": 0}", GatewayConfig.class).asyncResponseSeconds());
		assertEquals(0, OM.readValue("{" + servers + ", \"asyncResponseSeconds\": -5}", GatewayConfig.class).asyncResponseSeconds());
	}

	@Test
	void testParseSingleServerInServersMap() throws IOException {
		String json = """
				{
				  "servers": {
				    "main": {
				      "host": "main.example.org",
				      "port": 22,
				      "user": "main-user",
				      "keyFile": "/path/to/key"
				    }
				  },
				  "bridgePort": 51823
				}
				""";

		GatewayConfig cfg = OM.readValue(json, GatewayConfig.class);
		assertEquals(1, cfg.servers().size());
		assertTrue(cfg.servers().containsKey("main"));
		assertEquals("main", cfg.defaultServer()); // Auto-selected when only 1 server

		ServerConfig sc = cfg.servers().get("main");
		assertEquals("main.example.org", sc.host());
		assertEquals("main-user", sc.user());
		assertEquals("/path/to/key", sc.keyFile());
	}

	@Test
	void testMissingServersThrows() {
		String json = """
				{
				  "defaultServer": "main"
				}
				""";

		assertThrows(Exception.class, () -> OM.readValue(json, GatewayConfig.class));
	}

	@Test
	void testGlobalSensitiveWordsAreAddedToEachServer() throws IOException {
		String json = """
				{
				  "servers": {
				    "web": { "host": "web.example.org", "user": "deploy", "extraSensitiveWords": ["webhook"] },
				    "db":  { "host": "db.example.org", "user": "postgres" }
				  },
				  "extraSensitiveWords": ["tresor"]
				}
				""";

		GatewayConfig cfg = OM.readValue(json, GatewayConfig.class);
		assertEquals(List.of("tresor"), cfg.extraSensitiveWords());
		assertEquals(List.of("tresor", "webhook"), cfg.servers().get("web").extraSensitiveWords());
		assertEquals(List.of("tresor"), cfg.servers().get("db").extraSensitiveWords());
	}

	@Test
	void testServersInheritGlobalSettings() throws IOException {
		String json = """
				{
				  "servers": {
				    "web": {
				      "host": "web.example.org", "user": "deploy",
				      "denyPaths": ["/srv/secret/**"], "knownHostsFile": "/web/known_hosts",
				      "extraRiskPatterns": ["\\bdeploy\\b"], "blockedCommandPatterns": ["shutdown"],
				      "defaultTimeoutSeconds": 30, "maxOutputBytes": 2000, "maxFileBytes": 3000
				    },
				    "db": { "host": "db.example.org", "user": "postgres" }
				  },
				  "denyPaths": ["/global/**"],
				  "knownHostsFile": "/global/known_hosts",
				  "extraRiskPatterns": ["\\bpsql\\b"],
				  "blockedCommandPatterns": ["reboot"],
				  "defaultTimeoutSeconds": 60, "maxOutputBytes": 5000, "maxFileBytes": 6000
				}
				""";

		GatewayConfig cfg = OM.readValue(json, GatewayConfig.class);

		// server values win over global ones; pattern lists are combined
		ServerConfig web = cfg.servers().get("web");
		assertEquals(List.of("/srv/secret/**"), web.denyPaths());
		assertEquals("/web/known_hosts", web.knownHostsFile());
		assertEquals(List.of("\bpsql\b", "\bdeploy\b"), web.extraRiskPatterns());
		assertEquals(List.of("reboot", "shutdown"), web.blockedCommandPatterns());
		assertEquals(30, web.defaultTimeoutSeconds());
		assertEquals(2000, web.maxOutputBytes());
		assertEquals(3000, web.maxFileBytes());

		// unset server values are taken from the global ones
		ServerConfig db = cfg.servers().get("db");
		assertEquals(List.of("/global/**"), db.denyPaths());
		assertEquals("/global/known_hosts", db.knownHostsFile());
		assertEquals(List.of("\bpsql\b"), db.extraRiskPatterns());
		assertEquals(List.of("reboot"), db.blockedCommandPatterns());
		assertEquals(60, db.defaultTimeoutSeconds());
		assertEquals(5000, db.maxOutputBytes());
		assertEquals(6000, db.maxFileBytes());
	}

	@Test
	void testDefaultsWithoutGlobalSettings() throws IOException {
		GatewayConfig cfg = OM.readValue("""
				{ "servers": { "web": { "host": "web.example.org", "user": "deploy" } } }
				""", GatewayConfig.class);
		ServerConfig web = cfg.servers().get("web");
		assertEquals(GatewayConfig.DEFAULT_DENY_PATHS, web.denyPaths());
		assertNull(web.knownHostsFile());
		assertEquals(120, web.defaultTimeoutSeconds());
		assertEquals(1_000_000, web.maxOutputBytes());
		assertEquals(512 * 1024, web.maxFileBytes());
	}
}
