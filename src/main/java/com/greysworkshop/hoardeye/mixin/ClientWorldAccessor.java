package com.greysworkshop.hoardeye.mixin;

import net.minecraft.client.network.PendingUpdateManager;
import net.minecraft.client.world.ClientWorld;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The client's record of its own block guesses, for the sequence number each placement and break is acknowledged by. */
@Mixin(ClientWorld.class)
public interface ClientWorldAccessor {
	@Accessor("pendingUpdateManager")
	PendingUpdateManager hoardeye$pendingUpdates();
}
