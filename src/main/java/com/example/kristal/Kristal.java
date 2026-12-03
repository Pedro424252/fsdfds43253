package com.example.kristal;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.block.Blocks;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.decoration.EndCrystalEntity;
import net.minecraft.item.Items;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;

public class Kristal implements ClientModInitializer {
    // Kristal spawn olana kadar bekleme ve patlayana kadar zorlama tick sayıları
    private static final int SPAWN_WAIT_TICKS = 25;
    private static final int HIT_RETRY_TICKS = 20;

    // Tek oyunculu / entegre sunucu kuyruğu
    private record ServerPlaced(ServerWorld world, ServerPlayerEntity player, BlockPos pos, int hitsLeft) {
        ServerPlaced nextHit() {
            return new ServerPlaced(world, player, pos, hitsLeft - 1);
        }
    }

    // Uzak çok oyunculu sunucu kuyruğu (istemci tarafı)
    private record ClientPlaced(ClientWorld world, BlockPos pos, int waitTicks, int hitsLeft) {
        ClientPlaced tickWait() {
            return new ClientPlaced(world, pos, waitTicks - 1, hitsLeft);
        }

        ClientPlaced tickHit() {
            return new ClientPlaced(world, pos, waitTicks, hitsLeft - 1);
        }
    }

    private final List<ServerPlaced> serverQueue = new ArrayList<>();
    private final List<ClientPlaced> clientQueue = new ArrayList<>();
    private static boolean enabled = true;

    private static final KeyBinding.Category CATEGORY =
            KeyBinding.Category.create(Identifier.of("kristal", "main"));

    private static KeyBinding TOGGLE_KEY;

    private static boolean allowServer(MinecraftServer server) {
        return server != null;
    }

    @Override
    public void onInitializeClient() {
        TOGGLE_KEY = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.kristal.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_K, CATEGORY));

        // 1. Blok yerleştirme (hem tek oyunculu ServerWorld hem çok oyunculu ClientWorld)
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!enabled) return ActionResult.PASS;
            if (!player.getStackInHand(hand).isOf(Items.END_CRYSTAL)) return ActionResult.PASS;

            BlockPos base = hit.getBlockPos();
            if (!world.getBlockState(base).isOf(Blocks.OBSIDIAN) && !world.getBlockState(base).isOf(Blocks.BEDROCK)) {
                return ActionResult.PASS;
            }

            BlockPos above = base.up();
            Box checkBox = new Box(above).expand(0.5);

            // Tek oyunculu veya entegre sunucu
            if (world instanceof ServerWorld sw && player instanceof ServerPlayerEntity sp && allowServer(sw.getServer())) {
                serverQueue.add(new ServerPlaced(sw, sp, above, HIT_RETRY_TICKS));
            }
            // Harici çok oyunculu sunucu (istemci tarafı)
            else if (world instanceof ClientWorld cw && player.getEntityWorld().isClient()) {
                clientQueue.add(new ClientPlaced(cw, above, SPAWN_WAIT_TICKS, HIT_RETRY_TICKS));
            }

            return ActionResult.PASS;
        });

        // 2. Tek oyunculu / entegre sunucu tick işleyişi
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (!enabled) {
                serverQueue.clear();
                return;
            }

            List<ServerPlaced> nextServer = new ArrayList<>();
            for (ServerPlaced p : serverQueue) {
                if (p.world().getServer() != server || !allowServer(server)) continue;

                List<EndCrystalEntity> crystals = p.world().getEntitiesByClass(
                        EndCrystalEntity.class, new Box(p.pos()).expand(0.75), e -> e.isAlive()
                );

                boolean anyAlive = false;
                for (EndCrystalEntity c : crystals) {
                    c.damage(p.world(), p.world().getDamageSources().playerAttack(p.player()), 1.0F);
                    if (!c.isRemoved()) {
                        c.kill(p.world());
                    }
                    if (!c.isRemoved() && c.isAlive()) {
                        anyAlive = true;
                    }
                }

                if (anyAlive && p.hitsLeft() > 1) {
                    nextServer.add(p.nextHit());
                }
            }
            serverQueue.clear();
            serverQueue.addAll(nextServer);
        });

        // 3. İstemci tick işleyişi (K tuşu + çok oyunculu sunucuda kristale sürekli saldırı paketi)
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.options == null) return;

            while (TOGGLE_KEY.wasPressed()) {
                enabled = !enabled;
                if (client.player != null) {
                    client.player.sendMessage(
                            Text.literal("Kristal: " + (enabled ? "AÇIK" : "KAPALI")),
                            true
                    );
                }
            }

            if (!enabled || client.player == null || client.interactionManager == null) {
                clientQueue.clear();
                return;
            }

            // Tek oyunculu entegre sunucu çalışıyorsa ServerTickEvents zaten halleder
            if (client.isInSingleplayer()) {
                clientQueue.clear();
                return;
            }

            List<ClientPlaced> nextClient = new ArrayList<>();
            for (ClientPlaced p : clientQueue) {
                if (client.world != p.world()) continue;

                List<EndCrystalEntity> crystals = p.world().getEntitiesByClass(
                        EndCrystalEntity.class, new Box(p.pos()).expand(0.85), e -> e.isAlive()
                );

                if (!crystals.isEmpty()) {
                    for (EndCrystalEntity target : crystals) {
                        if (target.isRemoved()) continue;
                        client.interactionManager.attackEntity(client.player, target);
                    }
                    client.player.swingHand(Hand.MAIN_HAND);

                    if (p.hitsLeft() > 1) {
                        nextClient.add(p.tickHit());
                    }
                } else if (p.waitTicks() > 0) {
                    nextClient.add(p.tickWait());
                }
            }
            clientQueue.clear();
            clientQueue.addAll(nextClient);
        });
    }
}