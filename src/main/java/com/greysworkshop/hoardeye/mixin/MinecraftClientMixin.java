package com.greysworkshop.hoardeye.mixin;

import com.greysworkshop.hoardeye.BoxGrab;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * While the box bot runs, the gameplay keys do nothing: drop would throw the box in your hand on the ground, swap
 * hands would move it out of the hand it's placed from, and the hotbar keys would change what's in it. G still stops
 * the bot: it's read elsewhere. The presses made meanwhile are thrown away when it's done.
 */
@Mixin(MinecraftClient.class)
public abstract class MinecraftClientMixin {
	@Inject(method = "handleInputEvents", at = @At("HEAD"), cancellable = true)
	private void hoardeye$holdKeys(CallbackInfo ci) {
		if (BoxGrab.controlsInput()) ci.cancel();
	}

	/**
	 * Switching to another window opens the menu, which in single player stops the game: with the box standing there.
	 * It opens as usual once the box is back. Pressing Esc yourself is not this.
	 */
	@Inject(method = "openGameMenu", at = @At("HEAD"), cancellable = true)
	private void hoardeye$finishFirst(boolean pauseOnly, CallbackInfo ci) {
		if (BoxGrab.running() && !((MinecraftClient) (Object) this).isWindowFocused()) ci.cancel();
	}
}
