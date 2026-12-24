package com.greysworkshop.hoardeye;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.client.sound.PositionedSoundInstance;
import net.minecraft.sound.SoundEvent;
import net.minecraft.sound.SoundEvents;

import java.util.ArrayList;
import java.util.List;

/**
 * What the box bot shows and plays while it works: a panel at the top of the screen saying which step it's on and
 * what it's waiting for, coloured by how things stand, with a running clock while the box is out of storage; and a
 * few quiet note-block sounds at the moments that matter, so you know without looking.
 */
final class BoxHud {
	private BoxHud() {}

	/** How things stand: the panel's colour. */
	enum Tone {
		/** Doing a step. */
		WORKING(0xFF40E0FF),
		/** Waiting on the server longer than usual, or trying again. */
		WAITING(0xFFFFC040),
		/** A step the server has confirmed: the box is open and ready, or back with you. */
		READY(0xFF60E080),
		/** The box is out and something is wrong. */
		DANGER(0xFFFF5050);

		final int color;

		Tone(int color) {
			this.color = color;
		}
	}

	/** The moments worth a sound. */
	enum Cue { BOX_OUT, READY, RETRY, DESYNC, SECURED, DONE, WARN, FAIL }

	private static String flashTitle, flashDetail;
	private static Tone flashTone = Tone.READY;
	private static long flashUntil;

	static void cue(Cue cue) {
		if (!ModConfig.INSTANCE.boxPickerSounds) return;
		MinecraftClient client = MinecraftClient.getInstance();
		if (client.player == null) return;
		SoundEvent sound;
		float pitch, volume = 0.55f;
		switch (cue) {
			case BOX_OUT -> {
				sound = SoundEvents.BLOCK_NOTE_BLOCK_HAT.value();
				pitch = 1.3f;
				volume = 0.4f;
			}
			case READY -> {
				sound = SoundEvents.BLOCK_NOTE_BLOCK_CHIME.value();
				pitch = 1.6f;
			}
			case RETRY -> {
				sound = SoundEvents.BLOCK_NOTE_BLOCK_HAT.value();
				pitch = 0.7f;
				volume = 0.5f;
			}
			case DESYNC -> {
				sound = SoundEvents.BLOCK_NOTE_BLOCK_BASS.value();
				pitch = 1.0f;
			}
			case SECURED -> {
				sound = SoundEvents.BLOCK_NOTE_BLOCK_PLING.value();
				pitch = 1.5f;
				volume = 0.45f;
			}
			case DONE -> {
				sound = SoundEvents.BLOCK_NOTE_BLOCK_BELL.value();
				pitch = 1.2f;
				volume = 0.5f;
			}
			case WARN -> {
				sound = SoundEvents.BLOCK_NOTE_BLOCK_DIDGERIDOO.value();
				pitch = 1.0f;
				volume = 0.7f;
			}
			default -> {
				sound = SoundEvents.BLOCK_NOTE_BLOCK_DIDGERIDOO.value();
				pitch = 0.6f;
				volume = 0.9f;
			}
		}
		client.getSoundManager().play(PositionedSoundInstance.ui(sound, pitch, volume));
	}

	/** Shows how a run ended for a few seconds after it has. */
	static void flash(Tone tone, String title, String detail) {
		flashTone = tone;
		flashTitle = title;
		flashDetail = detail;
		flashUntil = System.currentTimeMillis() + 3500;
	}

	static void clearFlash() {
		flashUntil = 0;
	}

	public static void render(DrawContext context, RenderTickCounter counter) {
		MinecraftClient client = MinecraftClient.getInstance();
		TextRenderer font = client.textRenderer;
		List<String> lines = new ArrayList<>();
		List<Integer> colors = new ArrayList<>();
		Tone tone;
		float progress = -1;
		if (BoxGrab.running()) {
			tone = BoxGrab.hudTone();
			lines.add(BoxGrab.hudTitle());
			colors.add(0xFFF0F0F0);
			String detail = BoxGrab.hudDetail();
			if (!detail.isEmpty()) {
				lines.add(detail);
				colors.add(tone == Tone.WORKING ? 0xFFC8D0DC : tone.color);
			}
			String exposure = BoxGrab.hudExposure();
			if (exposure != null) {
				lines.add(exposure);
				colors.add(tone == Tone.DANGER ? Tone.DANGER.color : 0xFFFFA040);
			}
			lines.add(BoxGrab.hudHint());
			colors.add(0xFF9AA0AC);
			progress = BoxGrab.hudProgress();
		} else if (System.currentTimeMillis() < flashUntil) {
			tone = flashTone;
			lines.add(flashTitle);
			colors.add(tone.color);
			if (flashDetail != null && !flashDetail.isEmpty()) {
				lines.add(flashDetail);
				colors.add(0xFFC8D0DC);
			}
		} else {
			return;
		}
		int max = context.getScaledWindowWidth() - 24, width = 0;
		for (int i = 0; i < lines.size(); i++) {
			String line = lines.get(i);
			if (font.getWidth(line) > max) lines.set(i, font.trimToWidth(line, max - font.getWidth("…")) + "…");
			width = Math.max(width, font.getWidth(lines.get(i)));
		}
		width += 16;
		int height = lines.size() * 11 + 5 + (progress >= 0 ? 4 : 0);
		int x = (context.getScaledWindowWidth() - width) / 2, y = 8;
		context.fill(x, y, x + width, y + height, 0xE0101018);
		// The box is out and at risk: the edge pulses so it catches the eye.
		int edge = tone.color;
		if (tone == Tone.DANGER && System.currentTimeMillis() / 300 % 2 == 0) edge = 0xFF802828;
		context.drawStrokedRectangle(x, y, width, height, edge);
		context.fill(x + 1, y + 1, x + 4, y + height - 1, edge);
		for (int i = 0; i < lines.size(); i++) context.drawTextWithShadow(font, lines.get(i), x + 9, y + 4 + i * 11, colors.get(i));
		if (progress >= 0) {
			int barY = y + height - 5, barX = x + 9, barW = width - 18;
			context.fill(barX, barY, barX + barW, barY + 2, 0xFF2A2A36);
			context.fill(barX, barY, barX + Math.round(barW * Math.min(1, progress)), barY + 2, tone.color);
		}
	}
}
