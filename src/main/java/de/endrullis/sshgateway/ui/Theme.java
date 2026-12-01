package de.endrullis.sshgateway.ui;

import com.jthemedetecor.OsThemeDetector;
import javafx.application.ColorScheme;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.beans.property.ReadOnlyBooleanWrapper;
import javafx.scene.Scene;
import javafx.stage.Window;
import lombok.val;

import java.util.List;

/**
 * Light/dark theme that follows the operating system's color scheme, also when it changes while the app is running.
 * <p>
 * The system setting is detected with jSystemThemeDetector; if that is not supported on the current platform,
 * JavaFX's own platform preferences are used instead.
 */
final class Theme {
	private static final String BASE_STYLESHEET = "/review.css";
	private static final String DARK_STYLESHEET = "/dark.css";

	private static final ReadOnlyBooleanWrapper dark = new ReadOnlyBooleanWrapper(false);

	private Theme() {
	}

	/**
	 * Detects the system color scheme and starts listening for changes. Must be called on the FX thread.
	 */
	static void init() {
		dark.addListener((obs, was, isDark) -> applyToAllWindows());
		try {
			if (OsThemeDetector.isSupported()) {
				val detector = OsThemeDetector.getDetector();
				dark.set(detector.isDark());
				// the detector notifies on a background thread
				detector.registerListener(isDark -> Platform.runLater(() -> dark.set(isDark)));
				return;
			}
		} catch (Throwable t) {
			System.err.println("System theme detection failed, falling back to JavaFX platform preferences: " + t);
		}
		val colorScheme = Platform.getPreferences().colorSchemeProperty();
		dark.set(colorScheme.get() == ColorScheme.DARK);
		colorScheme.addListener((obs, old, scheme) -> dark.set(scheme == ColorScheme.DARK));
	}

	/**
	 * @return true while the dark theme is active
	 */
	static ReadOnlyBooleanProperty darkProperty() {
		return dark.getReadOnlyProperty();
	}

	/**
	 * Applies the current theme to the scene: stylesheets and the color scheme of the window decorations
	 * (e.g. the title bar on Windows and macOS).
	 */
	static void apply(Scene scene) {
		val isDark = dark.get();
		val sheets = isDark ? List.of(url(BASE_STYLESHEET), url(DARK_STYLESHEET)) : List.of(url(BASE_STYLESHEET));
		if (!scene.getStylesheets().equals(sheets)) scene.getStylesheets().setAll(sheets);
		scene.getPreferences().setColorScheme(isDark ? ColorScheme.DARK : ColorScheme.LIGHT);
	}

	private static void applyToAllWindows() {
		for (Window w : Window.getWindows()) {
			if (w.getScene() != null) apply(w.getScene());
		}
	}

	private static String url(String resource) {
		return Theme.class.getResource(resource).toExternalForm();
	}
}
