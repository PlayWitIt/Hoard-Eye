package com.greysworkshop.hoardeye.mixin;

import net.minecraft.client.network.ClientPlayerInteractionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ClientPlayerInteractionManager.class)
public interface InteractionManagerAccessor {
	/** The pause after one block breaks before the next can start; only runs down while digging, so a new box waits it out. */
	@Accessor("blockBreakingCooldown")
	void hoardeye$setBreakCooldown(int ticks);
}
