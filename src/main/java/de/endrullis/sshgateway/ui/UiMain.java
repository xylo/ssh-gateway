package de.endrullis.sshgateway.ui;

import de.endrullis.sshgateway.bridge.BridgeMain;
import de.endrullis.sshgateway.config.GatewayConfig;
import de.endrullis.sshgateway.config.ServerConfig;
import de.endrullis.sshgateway.mcp.GatewayTools;
import de.endrullis.sshgateway.mcp.McpServer;
import de.endrullis.sshgateway.mcp.ToolDef;
import de.endrullis.sshgateway.security.BridgeToken;
import de.endrullis.sshgateway.server.RunningCommands;
import de.endrullis.sshgateway.server.ServerContext;
import javafx.application.Platform;
import lombok.val;

import java.awt.EventQueue;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.event.ActionListener;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/**
 * Runs continuously in the user's normal desktop session (started manually, e.g. via double-click).
 * Contains the complete logic including JavaFX dialogs and listens on a local TCP port for the bridge
 * (see {@link BridgeMain}), instead of communicating directly over stdio.
 */
public final class UiMain {
	private UiMain() {
	}

	public static void run() throws Exception {
		val home = GatewayConfig.homeDir();
		Files.createDirectories(home);
		val cfg = GatewayConfig.load(home);

		val runningCommands = new RunningCommands();
		setupTrayIcon(cfg, home, runningCommands);

		val fxReady = new CountDownLatch(1);
		Platform.startup(fxReady::countDown);
		fxReady.await();
		Platform.setImplicitExit(false);
		// follow the system's light/dark color scheme
		Platform.runLater(Theme::init);

		val review = new FxReviewService(cfg.ideaCommand());
		val tokenFile = home.resolve("bridge.token");
		val token = BridgeToken.generate();
		BridgeToken.write(tokenFile, token);

		Map<String, ServerContext> serverContexts = new LinkedHashMap<>();
		for (ServerConfig sc : cfg.servers().values()) {
			serverContexts.put(sc.name(), ServerContext.create(home, sc));
		}

		try {
			val gatewayTools = new GatewayTools(serverContexts, cfg.defaultServer(), review, runningCommands,
					Duration.ofSeconds(cfg.asyncResponseSeconds()));
			val defs = gatewayTools.definitions();
			val instructions = GatewayTools.buildInstructions(cfg.servers(), cfg.defaultServer());

			val loopback = InetAddress.getLoopbackAddress();
			try (ServerSocket server = new ServerSocket(cfg.bridgePort(), 50, loopback)) {
				System.out.println("ssh-gateway UI ready for " + (serverContexts.size() == 1 ? "1 server:" : serverContexts.size() + " servers:"));
				for (ServerContext sc : serverContexts.values()) {
					System.out.println("  - " + sc.name() + ": " + sc.config().user() + "@" + sc.config().host() + ":" + sc.config().port()
							+ (sc.name().equals(cfg.defaultServer()) ? " [default]" : ""));
				}
				System.out.println("Configuration directory: " + home);
				System.out.println("Bridge token: " + tokenFile);
				System.out.println("Waiting for bridge connections on " + loopback.getHostAddress() + ":" + server.getLocalPort() + " ...");
				System.out.println("(This window/console must remain open as long as Claude needs to use the server.)");

				while (true) {
					val socket = server.accept();
					System.out.println("Bridge connected: " + socket.getRemoteSocketAddress());
					Thread.ofVirtual().name("bridge-session-", 0).start(() -> {
						try (socket) {
							handleConnection(socket, token, defs, instructions);
						} catch (IOException e) {
							System.out.println("Connection closed: " + e.getMessage());
						} finally {
							System.out.println("Bridge disconnected: " + socket.getRemoteSocketAddress());
						}
					});
				}
			}
		} finally {
			for (ServerContext ctx : serverContexts.values()) {
				try {
					ctx.close();
				} catch (Exception ignored) {
				}
			}
			Platform.exit();
		}
	}

	/**
	 * Sets up the system tray icon (double-click shows the running commands) with a tray menu to show the running
	 * commands, to open the configuration directory and to close the app.
	 */
	private static void setupTrayIcon(GatewayConfig cfg, Path home, RunningCommands runningCommands) {
		if (!SystemTray.isSupported()) {
			return;
		}
		val tray = SystemTray.getSystemTray();
		val trayIcon = getTrayIcon();
		String tooltip = cfg.servers().size() == 1
				? "SSH Gateway – " + cfg.servers().values().iterator().next().displayName()
				: "SSH Gateway (" + cfg.servers().size() + " servers)";
		trayIcon.setToolTip(tooltip);

		ActionListener showRunning = e -> {
			try {
				RunningCommandsWindow.show(runningCommands);
			} catch (IllegalStateException ex) {
				// JavaFX is not started yet (only possible right after the start of the app)
				System.err.println("Could not show running commands: " + ex.getMessage());
			}
		};
		// the tray icon's action event is triggered by a double-click (on Windows; platform dependent)
		trayIcon.addActionListener(showRunning);

		val popup = new PopupMenu();
		val runningItem = new MenuItem(runningItemLabel(0));
		runningItem.addActionListener(showRunning);
		// show the number of running commands directly in the menu
		// (counted in the event thread, so that concurrent changes cannot leave a stale number)
		runningCommands.addListener(() -> EventQueue.invokeLater(
				() -> runningItem.setLabel(runningItemLabel(runningCommands.list().size()))));
		popup.add(runningItem);

		val configDirItem = new MenuItem("Open configuration directory");
		configDirItem.addActionListener(e -> Thread.ofVirtual().name("open-config-dir").start(() -> {
			try {
				FileManager.open(home);
			} catch (IOException ex) {
				System.err.println("Could not open configuration directory: " + ex.getMessage());
				trayIcon.displayMessage("SSH Gateway", "Could not open configuration directory:\n" + home,
						TrayIcon.MessageType.ERROR);
			}
		}));
		popup.add(configDirItem);
		popup.addSeparator();

		val exitItem = new MenuItem("Exit");
		exitItem.addActionListener(e -> System.exit(0));
		popup.add(exitItem);

		trayIcon.setPopupMenu(popup);
		try {
			tray.add(trayIcon);
		} catch (Exception e) {
			System.err.println("Could not add tray icon: " + e);
		}
	}

	private static String runningItemLabel(int count) {
		return "Show running commands (" + count + ")";
	}

	/**
	 * Creates a tray icon with a server symbol.
	 *
	 * @return tray icon
	 */
	private static TrayIcon getTrayIcon() {
		return new TrayIcon(AppIcon.awtImage(), "SSH Gateway");
	}

	private static void handleConnection(Socket socket, String expectedToken, List<ToolDef> defs, String instructions) throws IOException {
		socket.setTcpNoDelay(true);
		val in = socket.getInputStream();
		val received = BridgeToken.readLine(in);
		if (received == null || !BridgeToken.matches(received, expectedToken)) {
			System.out.println("Connection rejected: invalid or missing token.");
			socket.close();
			return;
		}
		val out = new PrintStream(socket.getOutputStream(), true, StandardCharsets.UTF_8);
		new McpServer(out, defs, instructions).run(in);
	}
}
