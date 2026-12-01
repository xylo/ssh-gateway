package de.endrullis.sshgateway.ui;

import javafx.scene.image.Image;
import lombok.val;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Application icon (server symbol), used for the tray icon and all application windows.
 */
final class AppIcon {
	private static final int[] FX_SIZES = {16, 32, 48, 64, 128};

	private static List<Image> fxImages;

	private AppIcon() {
	}

	/**
	 * Draws the 16x16 base icon.
	 */
	static BufferedImage awtImage() {
		val image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB);
		val g2d = image.createGraphics();

		// Background
		g2d.setColor(new Color(45, 45, 48)); // Dark grey background
		g2d.fillRect(0, 0, 16, 16);

		// Server body
		g2d.setColor(new Color(100, 100, 100));
		g2d.fillRect(3, 4, 10, 8);

		// Server lines (slots)
		g2d.setColor(new Color(180, 180, 180));
		g2d.drawLine(4, 6, 12, 6);
		g2d.drawLine(4, 8, 12, 8);
		g2d.drawLine(4, 10, 12, 10);

		// Status indicator (SSH/Active)
		g2d.setColor(Color.CYAN);
		g2d.fillOval(12, 4, 2, 2);

		g2d.dispose();
		return image;
	}

	/**
	 * Returns the icon in several sizes for JavaFX stages (pixel-scaled to stay crisp).
	 * Must be called on the FX thread.
	 */
	static List<Image> fxImages() {
		if (fxImages == null) {
			val base = awtImage();
			val images = new ArrayList<Image>();
			for (int size : FX_SIZES) {
				images.add(toFxImage(scale(base, size)));
			}
			fxImages = List.copyOf(images);
		}
		return fxImages;
	}

	private static BufferedImage scale(BufferedImage src, int size) {
		val dst = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
		val g2d = dst.createGraphics();
		g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
		g2d.drawImage(src, 0, 0, size, size, null);
		g2d.dispose();
		return dst;
	}

	private static Image toFxImage(BufferedImage image) {
		try {
			val out = new ByteArrayOutputStream();
			ImageIO.write(image, "png", out);
			return new Image(new ByteArrayInputStream(out.toByteArray()));
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
