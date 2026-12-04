package de.endrullis.sshgateway.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;
import java.util.stream.Stream;

/**
 * Configuration for a single remote server.
 * <p>
 * Settings that can also be given globally (denyPaths, knownHostsFile, limits) stay unset (null or 0) here
 * if they are missing in the server's section; {@link GatewayConfig} then fills them in via
 * {@link #inherit(Defaults)} – from the global value or, if that is missing as well, the default.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ServerConfig(
		String name,
		String host,
		int port,
		String user,
		String keyFile,
		String knownHostsFile,
		List<String> denyPaths,
		List<String> extraRiskPatterns,
		List<String> blockedCommandPatterns,
		List<String> extraSensitiveWords,
		int defaultTimeoutSeconds,
		long maxOutputBytes,
		long maxFileBytes) {

	public ServerConfig {
		if (host == null || host.isBlank()) {
			throw new IllegalArgumentException("Server configuration: 'host' is missing");
		}
		if (user == null || user.isBlank()) {
			throw new IllegalArgumentException("Server configuration: 'user' is missing");
		}
		if (port <= 0) {
			port = 22;
		}
		if (knownHostsFile != null && knownHostsFile.isBlank()) knownHostsFile = null;
		if (defaultTimeoutSeconds < 0) defaultTimeoutSeconds = 0;
		if (maxOutputBytes < 0) maxOutputBytes = 0;
		if (maxFileBytes < 0) maxFileBytes = 0;
		denyPaths = denyPaths == null ? null : List.copyOf(denyPaths);
		extraRiskPatterns = extraRiskPatterns == null ? List.of() : List.copyOf(extraRiskPatterns);
		blockedCommandPatterns = blockedCommandPatterns == null ? List.of() : List.copyOf(blockedCommandPatterns);
		extraSensitiveWords = extraSensitiveWords == null ? List.of() : List.copyOf(extraSensitiveWords);
	}

	public String displayName() {
		return (name != null && !name.isBlank() ? name : host) + " (" + user + "@" + host + (port != 22 ? ":" + port : "") + ")";
	}

	public ServerConfig withName(String newName) {
		return new ServerConfig(newName, host, port, user, keyFile, knownHostsFile,
				denyPaths, extraRiskPatterns, blockedCommandPatterns, extraSensitiveWords, defaultTimeoutSeconds, maxOutputBytes, maxFileBytes);
	}

	/**
	 * Combines this server's settings with the global ones (which already contain the defaults):
	 * <ul>
	 *   <li>denyPaths, knownHostsFile and the limits: the server's value if set, otherwise the global one</li>
	 *   <li>extraRiskPatterns, blockedCommandPatterns and extraSensitiveWords: global entries plus the server's own ones</li>
	 * </ul>
	 */
	public ServerConfig inherit(Defaults global) {
		return new ServerConfig(name, host, port, user, keyFile,
				knownHostsFile != null ? knownHostsFile : global.knownHostsFile(),
				denyPaths != null ? denyPaths : global.denyPaths(),
				concat(global.extraRiskPatterns(), extraRiskPatterns),
				concat(global.blockedCommandPatterns(), blockedCommandPatterns),
				concat(global.extraSensitiveWords(), extraSensitiveWords),
				defaultTimeoutSeconds > 0 ? defaultTimeoutSeconds : global.defaultTimeoutSeconds(),
				maxOutputBytes > 0 ? maxOutputBytes : global.maxOutputBytes(),
				maxFileBytes > 0 ? maxFileBytes : global.maxFileBytes());
	}

	private static List<String> concat(List<String> a, List<String> b) {
		return Stream.concat(a.stream(), b.stream()).distinct().toList();
	}

	/**
	 * Global settings (with defaults already applied) that servers inherit, see {@link #inherit(Defaults)}.
	 */
	public record Defaults(String knownHostsFile, List<String> denyPaths, List<String> extraRiskPatterns,
	                       List<String> blockedCommandPatterns, List<String> extraSensitiveWords,
	                       int defaultTimeoutSeconds, long maxOutputBytes, long maxFileBytes) {
	}
}
