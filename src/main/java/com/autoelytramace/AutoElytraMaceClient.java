package com.autoelytramace;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.event.client.player.ClientPreAttackCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.LivingEntity;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.ClientCommandC2SPacket;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import org.lwjgl.glfw.GLFW;

/**
 * Auto Elytra Mace (client-side only, no mixins).
 *
 * Flow: pre-attack with Mace while gliding and fallDistance > 1.5 -> stop gliding,
 * let the vanilla attack run, then re-send START_FALL_FLYING on the next tick.
 */
public class AutoElytraMaceClient implements ClientModInitializer {

    private static final float MIN_FALL_DISTANCE = 1.5f;
    private static final double SWAP_RANGE = 6.0;

    private static boolean enabled = true;
    private static boolean autoSwap = false;

    private static KeyBinding toggleKey;
    private static KeyBinding swapToggleKey;

    /** Set when we cancelled gliding and must re-engage on the next tick. */
    private static boolean pendingReengage = false;
    /** Hotbar slot to restore after a Mace swap (-1 = none). */
    private static int previousSlot = -1;

    private static final String CATEGORY = "key.categories.autoelytramace";

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.autoelytramace.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_Z, CATEGORY));
        swapToggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.autoelytramace.toggle_swap", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_X, CATEGORY));

        ClientPreAttackCallback.EVENT.register(AutoElytraMaceClient::onPreAttack);
        ClientTickEvents.END_CLIENT_TICK.register(AutoElytraMaceClient::onTick);
    }

    /** Return false so the vanilla attack still executes. */
    private static boolean onPreAttack(MinecraftClient client, ClientPlayerEntity player, int clickCount) {
        if (!enabled || client.world == null || client.getNetworkHandler() == null) return false;
        if (!player.isGliding()) return false;
        if (!player.getMainHandStack().isOf(Items.MACE)) return false;
        if (player.fallDistance <= MIN_FALL_DISTANCE) return false;

        HitResult hit = client.crosshairTarget;
        if (hit == null || hit.getType() != HitResult.Type.ENTITY) return false;
        if (!(((EntityHitResult) hit).getEntity() instanceof LivingEntity)) return false;

        // Drop out of glide this tick; fallDistance is untouched so the attack uses it.
        player.stopGliding();
        pendingReengage = true;
        return false;
    }

    private static void onTick(MinecraftClient client) {
        // Keybinds
        while (toggleKey.wasPressed()) {
            enabled = !enabled;
            if (client.player != null) {
                client.player.sendMessage(Text.literal("Auto Elytra Mace: " + (enabled ? "ON" : "OFF")), true);
            }
        }
        while (swapToggleKey.wasPressed()) {
            autoSwap = !autoSwap;
            if (client.player != null) {
                client.player.sendMessage(Text.literal("Auto-Swap: " + (autoSwap ? "ON" : "OFF")), true);
            }
        }

        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null || client.getNetworkHandler() == null
                || client.interactionManager == null) {
            pendingReengage = false;
            previousSlot = -1;
            return;
        }
        if (!enabled) return;

        // Re-engage flight on the tick after the attack.
        if (pendingReengage) {
            if (player.isOnGround() || player.isTouchingWater()) {
                pendingReengage = false;
            } else if (player.getEquippedStack(EquipmentSlot.CHEST).isOf(Items.ELYTRA)) {
                client.getNetworkHandler().sendPacket(
                        new ClientCommandC2SPacket(player, ClientCommandC2SPacket.Mode.START_FALL_FLYING));
                player.startGliding();
                pendingReengage = false;
                restorePreviousSlot(player);
            } else if (autoSwap && equipElytraFromHotbar(client, player)) {
                // Elytra equipped this tick; start gliding next tick.
            } else {
                pendingReengage = false;
            }
            return;
        }

        if (!autoSwap) return;

        // Swap to Mace when diving at a living target.
        if (player.isGliding() && player.fallDistance > MIN_FALL_DISTANCE
                && !player.getMainHandStack().isOf(Items.MACE)
                && client.crosshairTarget instanceof EntityHitResult ehr
                && ehr.getEntity() instanceof LivingEntity
                && player.squaredDistanceTo(ehr.getEntity()) <= SWAP_RANGE * SWAP_RANGE) {
            int slot = findHotbarSlot(player, Items.MACE);
            if (slot != -1) {
                previousSlot = player.getInventory().selectedSlot;
                player.getInventory().selectedSlot = slot;
            }
        } else if (previousSlot != -1 && !player.getMainHandStack().isOf(Items.MACE)) {
            previousSlot = -1;
        } else if (previousSlot != -1 && !player.isGliding() && player.isOnGround()) {
            restorePreviousSlot(player);
        }
    }

    /** Right-clicking an Elytra in the hotbar swaps it with the worn chestplate. */
    private static boolean equipElytraFromHotbar(MinecraftClient client, ClientPlayerEntity player) {
        int slot = findHotbarSlot(player, Items.ELYTRA);
        if (slot == -1) return false;
        int old = player.getInventory().selectedSlot;
        player.getInventory().selectedSlot = slot;
        client.interactionManager.interactItem(player, Hand.MAIN_HAND);
        player.getInventory().selectedSlot = old;
        pendingReengage = true; // try START_FALL_FLYING next tick
        return true;
    }

    private static void restorePreviousSlot(ClientPlayerEntity player) {
        if (previousSlot >= 0 && previousSlot < 9) {
            player.getInventory().selectedSlot = previousSlot;
        }
        previousSlot = -1;
    }

    private static int findHotbarSlot(ClientPlayerEntity player, net.minecraft.item.Item item) {
        for (int i = 0; i < 9; i++) {
            if (player.getInventory().getStack(i).isOf(item)) return i;
        }
        return -1;
    }
}
