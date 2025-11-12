package org.ppdmod.ppdproject;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.Holder;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundStopSoundPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

@Mod.EventBusSubscriber(modid = "ppdproject")
public class Command {

    private static final Map<UUID, Map<String, SoundInstance>> activeSounds = new ConcurrentHashMap<>();
    private static final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(8);
    private static final int DEFAULT_DURATION_TICKS = 100; // 5 секунд по умолчанию

    @SubscribeEvent
    public static void onRegisterCommands(RegisterCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();

        dispatcher.register(Commands.literal("sounds")
                .then(Commands.literal("play")
                        .then(Commands.argument("sound", StringArgumentType.string())
                                .then(Commands.argument("players", EntityArgument.players())
                                        .then(Commands.argument("loop", IntegerArgumentType.integer(0, 1))
                                                .then(Commands.argument("volume", FloatArgumentType.floatArg(0.0f, 10.0f))
                                                        .executes(ctx -> playSound(ctx, DEFAULT_DURATION_TICKS))
                                                        .then(Commands.argument("duration", IntegerArgumentType.integer(1, 72000))
                                                                .executes(ctx -> playSound(ctx, IntegerArgumentType.getInteger(ctx, "duration")))
                                                        )
                                                )
                                        )
                                )
                        )
                )
                .then(Commands.literal("stop")
                        .then(Commands.argument("sound", StringArgumentType.string())
                                .then(Commands.argument("players", EntityArgument.players())
                                        .executes(ctx -> stopSound(ctx, 0))
                                        .then(Commands.argument("fadeout", IntegerArgumentType.integer(1, 100))
                                                .executes(ctx -> stopSound(ctx, IntegerArgumentType.getInteger(ctx, "fadeout")))
                                        )
                                )
                        )
                )
                .then(Commands.literal("list")
                        .executes(Command::listSounds)
                )
        );
    }

    private static int playSound(CommandContext<CommandSourceStack> ctx, int duration) {
        try {
            String soundName = StringArgumentType.getString(ctx, "sound");
            Collection<ServerPlayer> players = EntityArgument.getPlayers(ctx, "players");
            int loop = IntegerArgumentType.getInteger(ctx, "loop");
            float volume = FloatArgumentType.getFloat(ctx, "volume");

            // Безопасный парсинг ResourceLocation
            ResourceLocation soundId;
            try {
                soundId = ResourceLocation.tryParse(soundName);
                if (soundId == null) {
                    throw new IllegalArgumentException("Invalid sound format");
                }
            } catch (Exception e) {
                ctx.getSource().sendFailure(Component.literal("§cНеверный формат звука: " + soundName + ". Используйте формат: namespace:path"));
                return 0;
            }

            // Получаем или создаем SoundEvent
            SoundEvent soundEvent = ForgeRegistries.SOUND_EVENTS.getValue(soundId);
            if (soundEvent == null) {
                soundEvent = SoundEvent.createVariableRangeEvent(soundId);
            }

            Holder<SoundEvent> soundHolder = Holder.direct(soundEvent);

            int successCount = 0;
            for (ServerPlayer player : players) {
                try {
                    if (player == null || player.connection == null || player.isRemoved()) {
                        continue;
                    }

                    // Звук привязывается к позиции игрока (локально)
                    ClientboundSoundPacket packet = new ClientboundSoundPacket(
                            soundHolder,
                            SoundSource.MASTER,
                            player.getX(),
                            player.getY(),
                            player.getZ(),
                            volume,
                            1.0f,
                            player.getRandom().nextLong()
                    );
                    player.connection.send(packet);

                    SoundInstance instance = new SoundInstance(
                            soundName,
                            soundId,
                            soundHolder,
                            volume,
                            loop == 1,
                            duration,
                            player
                    );

                    Map<String, SoundInstance> playerSounds = activeSounds.computeIfAbsent(
                            player.getUUID(),
                            k -> new ConcurrentHashMap<>()
                    );

                    // Останавливаем предыдущий звук с таким же именем
                    SoundInstance oldInstance = playerSounds.get(soundName);
                    if (oldInstance != null) {
                        oldInstance.isLooping = false;
                        if (oldInstance.loopTask != null && !oldInstance.loopTask.isDone()) {
                            oldInstance.loopTask.cancel(false);
                        }
                    }

                    playerSounds.put(soundName, instance);

                    if (loop == 1) {
                        scheduleLoop(instance);
                    }

                    successCount++;
                } catch (Exception e) {
                    // Логируем ошибку, но продолжаем для других игроков
                    System.err.println("Failed to play sound for player " + player.getName().getString() + ": " + e.getMessage());
                }
            }

            if (successCount > 0) {
                final int count = successCount;
                final int durationSeconds = duration / 20;
                ctx.getSource().sendSuccess(() -> Component.literal(
                        "§aЗвук '" + soundName + "' воспроизведён для " + count + " игроков" +
                                (loop == 1 ? " §7(зацикливание каждые " + durationSeconds + " сек)" : "")
                ), true);
                return 1;
            } else {
                ctx.getSource().sendFailure(Component.literal("§cНе удалось воспроизвести звук ни для одного игрока"));
                return 0;
            }
        } catch (Exception e) {
            ctx.getSource().sendFailure(Component.literal("§cОшибка: " + e.getMessage()));
            e.printStackTrace();
            return 0;
        }
    }

    private static void scheduleLoop(SoundInstance instance) {
        if (instance == null || instance.player == null) {
            return;
        }

        ScheduledFuture<?> future = scheduler.schedule(() -> {
            try {
                if (!instance.isLooping) {
                    return;
                }

                ServerPlayer player = instance.player;
                if (player == null || player.isRemoved() || player.connection == null) {
                    instance.isLooping = false;
                    cleanupSound(player.getUUID(), instance.soundKey);
                    return;
                }

                Map<String, SoundInstance> sounds = activeSounds.get(player.getUUID());
                if (sounds != null && sounds.containsKey(instance.soundKey)) {
                    // Звук снова привязывается к текущей позиции игрока
                    ClientboundSoundPacket packet = new ClientboundSoundPacket(
                            instance.soundHolder,
                            SoundSource.MASTER,
                            player.getX(),
                            player.getY(),
                            player.getZ(),
                            instance.volume,
                            1.0f,
                            player.getRandom().nextLong()
                    );
                    player.connection.send(packet);

                    // Планируем следующую итерацию
                    scheduleLoop(instance);
                }
            } catch (Exception e) {
                System.err.println("Error in sound loop: " + e.getMessage());
                instance.isLooping = false;
            }
        }, instance.durationTicks * 50L, TimeUnit.MILLISECONDS);

        instance.loopTask = future;
    }

    private static int stopSound(CommandContext<CommandSourceStack> ctx, int fadeoutTicks) {
        try {
            String soundKey = StringArgumentType.getString(ctx, "sound");
            Collection<ServerPlayer> players = EntityArgument.getPlayers(ctx, "players");

            int successCount = 0;
            for (ServerPlayer player : players) {
                try {
                    if (player == null || player.connection == null) {
                        continue;
                    }

                    Map<String, SoundInstance> playerSounds = activeSounds.get(player.getUUID());

                    if (playerSounds != null && playerSounds.containsKey(soundKey)) {
                        SoundInstance instance = playerSounds.get(soundKey);

                        // Останавливаем зацикливание
                        instance.isLooping = false;
                        if (instance.loopTask != null && !instance.loopTask.isDone()) {
                            instance.loopTask.cancel(false);
                        }

                        if (fadeoutTicks > 0) {
                            // Применяем fadeout через плавное уменьшение громкости
                            applyVolumeFadeout(player, instance, fadeoutTicks);
                        } else {
                            // Немедленная остановка
                            stopSoundImmediately(player, instance.soundId);
                        }

                        playerSounds.remove(soundKey);

                        if (playerSounds.isEmpty()) {
                            activeSounds.remove(player.getUUID());
                        }

                        successCount++;
                    }
                } catch (Exception e) {
                    System.err.println("Failed to stop sound for player " + player.getName().getString() + ": " + e.getMessage());
                }
            }

            if (successCount > 0) {
                final int count = successCount;
                String fadeMsg = fadeoutTicks > 0 ? " с fadeout" : "";
                ctx.getSource().sendSuccess(() -> Component.literal(
                        "§aЗвук '" + soundKey + "' остановлен для " + count + " игроков" + fadeMsg
                ), true);
                return 1;
            } else {
                ctx.getSource().sendFailure(Component.literal("§cЗвук не найден ни у одного игрока"));
                return 0;
            }
        } catch (Exception e) {
            ctx.getSource().sendFailure(Component.literal("§cОшибка: " + e.getMessage()));
            e.printStackTrace();
            return 0;
        }
    }

    private static void stopSoundImmediately(ServerPlayer player, ResourceLocation soundId) {
        try {
            if (player != null && player.connection != null && !player.isRemoved()) {
                ClientboundStopSoundPacket stopPacket = new ClientboundStopSoundPacket(
                        soundId,
                        SoundSource.MASTER
                );
                player.connection.send(stopPacket);
            }
        } catch (Exception e) {
            System.err.println("Failed to stop sound immediately: " + e.getMessage());
        }
    }

    private static void applyVolumeFadeout(ServerPlayer player, SoundInstance instance, int fadeoutTicks) {
        // СНАЧАЛА останавливаем оригинальный звук
        stopSoundImmediately(player, instance.soundId);

        // Затем воспроизводим новый экземпляр с плавным fadeout
        final int steps = Math.min(fadeoutTicks, 20); // Ограничиваем количество шагов до 20
        final long stepDelayMs = (fadeoutTicks * 50L) / steps; // Распределяем по времени

        for (int i = 0; i < steps; i++) {
            final int step = i;

            scheduler.schedule(() -> {
                try {
                    if (player == null || player.isRemoved() || player.connection == null) {
                        return;
                    }

                    // Вычисляем текущую громкость (убывает от instance.volume до 0)
                    float currentVolume = instance.volume * (1.0f - ((float) step / steps));

                    if (currentVolume > 0.01f) {
                        // Останавливаем предыдущий шаг и воспроизводим новый с меньшей громкостью
                        stopSoundImmediately(player, instance.soundId);

                        ClientboundSoundPacket packet = new ClientboundSoundPacket(
                                instance.soundHolder,
                                SoundSource.MASTER,
                                player.getX(),
                                player.getY(),
                                player.getZ(),
                                Math.max(0.01f, currentVolume),
                                1.0f,
                                player.getRandom().nextLong()
                        );
                        player.connection.send(packet);
                    }
                } catch (Exception e) {
                    System.err.println("Error in fadeout step: " + e.getMessage());
                }
            }, step * stepDelayMs, TimeUnit.MILLISECONDS);
        }

        // Финальная остановка в конце fadeout
        scheduler.schedule(() -> {
            stopSoundImmediately(player, instance.soundId);
        }, fadeoutTicks * 50L + 100L, TimeUnit.MILLISECONDS);
    }

    private static void cleanupSound(UUID playerUUID, String soundKey) {
        try {
            Map<String, SoundInstance> playerSounds = activeSounds.get(playerUUID);
            if (playerSounds != null) {
                playerSounds.remove(soundKey);
                if (playerSounds.isEmpty()) {
                    activeSounds.remove(playerUUID);
                }
            }
        } catch (Exception e) {
            System.err.println("Error cleaning up sound: " + e.getMessage());
        }
    }

    private static int listSounds(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();

        try {
            if (!(source.getEntity() instanceof ServerPlayer player)) {
                source.sendFailure(Component.literal("§cКоманда доступна только игрокам"));
                return 0;
            }

            Map<String, SoundInstance> playerSounds = activeSounds.get(player.getUUID());

            if (playerSounds == null || playerSounds.isEmpty()) {
                source.sendSuccess(() -> Component.literal("§eНет активных звуков"), false);
                return 1;
            }

            source.sendSuccess(() -> Component.literal("§6=== Активные звуки ==="), false);

            playerSounds.forEach((key, instance) -> {
                try {
                    String loopStatus = instance.isLooping ? "§a[ЗАЦИКЛЕН]" : "§7[ОДИН РАЗ]";
                    int durationSec = instance.durationTicks / 20;
                    source.sendSuccess(() -> Component.literal(
                            "§f• §e" + key + " " + loopStatus +
                                    " §7(Громкость: §f" + String.format("%.1f", instance.volume) +
                                    "§7, Длительность: §f" + durationSec + "с§7)"
                    ), false);
                } catch (Exception e) {
                    System.err.println("Error listing sound: " + e.getMessage());
                }
            });

            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("§cОшибка: " + e.getMessage()));
            e.printStackTrace();
            return 0;
        }
    }

    private static class SoundInstance {
        final String soundKey;
        final ResourceLocation soundId;
        final Holder<SoundEvent> soundHolder;
        final float volume;
        volatile boolean isLooping;
        final int durationTicks;
        final ServerPlayer player;
        volatile ScheduledFuture<?> loopTask;

        SoundInstance(String soundKey, ResourceLocation soundId, Holder<SoundEvent> soundHolder,
                      float volume, boolean isLooping, int durationTicks, ServerPlayer player) {
            this.soundKey = soundKey;
            this.soundId = soundId;
            this.soundHolder = soundHolder;
            this.volume = volume;
            this.isLooping = isLooping;
            this.durationTicks = durationTicks;
            this.player = player;
            this.loopTask = null;
        }
    }
}
