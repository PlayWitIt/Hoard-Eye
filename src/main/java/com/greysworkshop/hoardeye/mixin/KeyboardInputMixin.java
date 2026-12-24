package com.greysworkshop.hoardeye.mixin;

import com.greysworkshop.hoardeye.BoxGrab;
import net.minecraft.client.input.Input;
import net.minecraft.client.input.KeyboardInput;
import net.minecraft.util.PlayerInput;
import net.minecraft.util.math.Vec2f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * While the box bot runs, it does the walking: the keys can't walk you away from a box on the ground, and it never
 * crouches, which would stop a box opening. Crouching is read from this input, and sent to the server from it.
 */
@Mixin(KeyboardInput.class)
public abstract class KeyboardInputMixin extends Input {
	@Inject(method = "tick", at = @At("TAIL"))
	private void hoardeye$botDrives(CallbackInfo ci) {
		PlayerInput bot = BoxGrab.botInput();
		if (bot == null) return;
		this.playerInput = bot;
		float forward = bot.forward() == bot.backward() ? 0 : bot.forward() ? 1 : -1;
		float sideways = bot.left() == bot.right() ? 0 : bot.left() ? 1 : -1;
		this.movementVector = new Vec2f(sideways, forward).normalize();
	}
}
