package com.greysworkshop.hoardeye.mixin;

import com.greysworkshop.hoardeye.BoxGrab;
import com.greysworkshop.hoardeye.ServerSync;
import com.greysworkshop.hoardeye.Sight;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayNetworkHandler;
import net.minecraft.entity.ItemEntity;
import net.minecraft.network.packet.s2c.play.CloseScreenS2CPacket;
import net.minecraft.network.packet.s2c.play.ExplosionS2CPacket;
import net.minecraft.network.packet.s2c.play.InventoryS2CPacket;
import net.minecraft.network.packet.s2c.play.ItemPickupAnimationS2CPacket;
import net.minecraft.network.packet.s2c.play.OpenScreenS2CPacket;
import net.minecraft.network.packet.s2c.play.PlayerActionResponseS2CPacket;
import net.minecraft.network.packet.s2c.play.StatisticsS2CPacket;
import net.minecraft.network.packet.s2c.play.WorldEventS2CPacket;
import net.minecraft.world.WorldEvents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * What the server says, for the box bot's confirmations and for remembering broken containers.
 *
 * <p>Every handler here is first called on the network thread, which only queues the packet and stops, and then again
 * on the game thread, which applies it. TAIL is only ever reached on the game thread, after the packet has been
 * applied: so these see the world as the packet left it, and never race the bot, which also runs on the game thread.
 */
@Mixin(ClientPlayNetworkHandler.class)
public abstract class ClientPlayNetworkHandlerMixin {
	/** The server telling us a block really broke, or blew up: what a chest hider never sends. */
	@Inject(method = "onWorldEvent", at = @At("TAIL"))
	private void hoardeye$blockBroken(WorldEventS2CPacket packet, CallbackInfo ci) {
		if (packet.getEventId() == WorldEvents.BLOCK_BROKEN) Sight.broken(packet.getPos());
	}

	@Inject(method = "onExplosion", at = @At("TAIL"))
	private void hoardeye$explosion(ExplosionS2CPacket packet, CallbackInfo ci) {
		Sight.exploded(packet.center(), packet.radius());
	}

	@Inject(method = "onOpenScreen", at = @At("TAIL"))
	private void hoardeye$openScreen(OpenScreenS2CPacket packet, CallbackInfo ci) {
		ServerSync.onOpenScreen(packet.getSyncId(), packet.getScreenHandlerType());
		BoxGrab.onOpenScreen(packet.getSyncId(), packet.getScreenHandlerType());
	}

	@Inject(method = "onInventory", at = @At("TAIL"))
	private void hoardeye$inventory(InventoryS2CPacket packet, CallbackInfo ci) {
		ServerSync.onInventory(packet.syncId());
	}

	@Inject(method = "onCloseScreen", at = @At("TAIL"))
	private void hoardeye$closeScreen(CloseScreenS2CPacket packet, CallbackInfo ci) {
		ServerSync.onServerClosedScreen(packet.getSyncId());
	}

	/** The answer to a request for statistics: the box bot's way of knowing the server has caught up. */
	@Inject(method = "onStatistics", at = @At("TAIL"))
	private void hoardeye$statistics(StatisticsS2CPacket packet, CallbackInfo ci) {
		ServerSync.onStatsAnswered();
	}

	/** The server has dealt with a placement or a break: from now on the client shows its block, not a guess. */
	@Inject(method = "onPlayerActionResponse", at = @At("TAIL"))
	private void hoardeye$ack(PlayerActionResponseS2CPacket packet, CallbackInfo ci) {
		ServerSync.onAck(packet.sequence());
	}

	/** Who picked up what. At the head, while the item is still in the world to be looked at. */
	@Inject(method = "onItemPickupAnimation", at = @At("HEAD"))
	private void hoardeye$pickup(ItemPickupAnimationS2CPacket packet, CallbackInfo ci) {
		MinecraftClient client = MinecraftClient.getInstance();
		// The network thread's call only queues the packet; the game thread's is the real one.
		if (!client.isOnThread() || client.world == null) return;
		if (client.world.getEntityById(packet.getEntityId()) instanceof ItemEntity item) {
			ServerSync.onPickup(packet.getEntityId(), packet.getCollectorEntityId(), item.getStack().copy());
		}
	}
}
