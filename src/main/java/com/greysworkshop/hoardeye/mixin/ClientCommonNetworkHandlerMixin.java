package com.greysworkshop.hoardeye.mixin;

import com.greysworkshop.hoardeye.ServerSync;
import net.minecraft.client.network.ClientCommonNetworkHandler;
import net.minecraft.network.packet.Packet;
import net.minecraft.network.packet.c2s.play.ClientStatusC2SPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Counts every request for statistics, whoever sends it (the statistics screen does too). Each gets exactly one answer,
 * in order, so counting them all is how the box bot knows which answer is its own.
 */
@Mixin(ClientCommonNetworkHandler.class)
public abstract class ClientCommonNetworkHandlerMixin {
	@Inject(method = "sendPacket", at = @At("HEAD"))
	private void hoardeye$countStatsRequests(Packet<?> packet, CallbackInfo ci) {
		if (packet instanceof ClientStatusC2SPacket status && status.getMode() == ClientStatusC2SPacket.Mode.REQUEST_STATS) ServerSync.onStatsRequested();
	}
}
