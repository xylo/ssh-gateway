package de.endrullis.sshgateway.ui;

import lombok.val;

import java.awt.Desktop;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Opens directories in the platform's file manager (Windows, macOS, Linux).
 */
final class FileManager {
	private FileManager() {
	}

	/**
	 * Opens the given directory in the file manager.
	 *
	 * @throws IOException if the directory does not exist or no file manager could be started
	 */
	static void open(Path dir) throws IOException {
		if (!Files.isDirectory(dir)) {
			throw new IOException("Directory does not exist: " + dir);
		}
		// prefer explicit OS commands, since Desktop.open() is unreliable on some Linux desktops
		val command = osCommand(dir);
		if (command != null) {
			try {
				new ProcessBuilder(command).inheritIO().start();
				return;
			} catch (IOException e) {
				// fall back to java.awt.Desktop below
			}
		}
		if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
			Desktop.getDesktop().open(dir.toFile());
			return;
		}
		throw new IOException("No file manager available to open " + dir);
	}

	/**
	 * @return the OS-specific command to open the directory, or null for unknown operating systems
	 */
	private static List<String> osCommand(Path dir) {
		val os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
		val path = dir.toAbsolutePath().toString();
		if (os.contains("win")) return List.of("explorer.exe", path);
		if (os.contains("mac")) return List.of("open", path);
		if (os.contains("nux") || os.contains("nix") || os.contains("bsd")) return List.of("xdg-open", path);
		return null;
	}
}
