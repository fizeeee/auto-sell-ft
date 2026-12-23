package com.sellhelper.logic;

import com.sellhelper.config.SellHelperConfig;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.c2s.play.UpdateSelectedSlotC2SPacket;
import net.minecraft.registry.Registries;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.util.Identifier;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.util.Locale;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Core automation logic for SellHelper.
 */
public class SellHelperLogic {

    // ------------------------------------------------------------------ messages
    // Все сравнения идут через toLowerCase(Locale.ROOT).
    // Строки ниже должны быть в НИЖНЕМ регистре и с КИРИЛЛИЧЕСКИМИ буквами.

    /** Сервер пишет это, когда игрок в AFK-режиме. */
    private static final String AFK_MESSAGE = "данная команда недоступна в режиме afk";

    /** Сервер пишет это, когда хранилище AH переполнено. */
    private static final String AH_FULL_1 = "освободите хранилище";
    private static final String AH_FULL_2 = "арендуйте больше слотов";

    /** Сообщение о покупке лота. */
    private static final String PURCHASE_1 = "у вас купили";
    private static final String PURCHASE_2 = "на /ah";

    // ------------------------------------------------------------------ GUI slots (mode 0)
    // Если на вашем сервере /ah GUI устроен иначе, поменяйте эти два числа.

    /** Слот «перевыставить» в /ah GUI. */
    private static final int RESELL_GUI_SLOT_1 = 46;

    /** Слот подтверждения во втором окне. */
    private static final int RESELL_GUI_SLOT_2 = 52;

    // ------------------------------------------------------------------ state

    private final AtomicBoolean active       = new AtomicBoolean(false);
    private final AtomicBoolean cycleRunning = new AtomicBoolean(false);

    private volatile boolean inFailback = false;

    private volatile ScheduledFuture<?> resellTimer = null;
    private volatile ScheduledFuture<?> sellCooldownTimer = null;

    /** Защита от повторного запуска анти-АФК, пока идёт движение. */
    private final AtomicBoolean antiAfkRunning = new AtomicBoolean(false);

    /** Действие, которое нужно повторить после сброса AFK. */
    private volatile Runnable pendingAfkAction = null;

    /** Поток анти-АФК, чтобы можно было прервать его при выключении мода. */
    private volatile Thread antiAfkThread = null;

    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "SellHelper-Scheduler");
                t.setDaemon(true);
                return t;
            });

    // ------------------------------------------------------------------ public API

    public void toggle() {
        if (active.get()) deactivate();
        else              activate();
    }

    public boolean isActive() {
        return active.get();
    }

    public void onChatMessage(String message) {
        if (message == null) return;
        String lower = message.toLowerCase(Locale.ROOT);

        // AFK → идём вперёд 2 блока, назад 2 блока, повторяем прерванное действие
        if (lower.contains(AFK_MESSAGE)) {
            if (active.get() && antiAfkRunning.compareAndSet(false, true)) {
                cancelSellCooldown();
                cycleRunning.set(false);
                startAntiAfk();
            }
            return;
        }

        // AH full → уходим в failback
        if (lower.contains(AH_FULL_1) || lower.contains(AH_FULL_2)) {
            if (active.get() && !inFailback) {
                cancelSellCooldown();
                pendingAfkAction = null;
                cycleRunning.set(false);
                inFailback = true;
                startFailbackTimer();
            }
            return;
        }

        // Покупка лота → выходим из failback, возобновляем продажу
        if (lower.contains(PURCHASE_1) && lower.contains(PURCHASE_2)) {
            boolean wasInFailback = inFailback;
            stopReselTimer();
            inFailback = false;
            pendingAfkAction = null;
            if (wasInFailback) {
                closeAnyScreen();
            }
            if (active.get()) {
                scheduleAfter(this::startCycle, rnd(300, 600));
            }
        }
    }

    // ------------------------------------------------------------------ activation

    private void activate() {
        if (active.compareAndSet(false, true)) {
            startCycle();
        }
    }

    private void deactivate() {
        active.set(false);
        cycleRunning.set(false);
        inFailback = false;
        pendingAfkAction = null;
        antiAfkRunning.set(false);

        cancelSellCooldown();
        stopReselTimer();

        Thread t = antiAfkThread;
        if (t != null) {
            t.interrupt();
        }

        runOnMain(() -> {
            MinecraftClient client = MinecraftClient.getInstance();
            client.options.forwardKey.setPressed(false);
            client.options.backKey.setPressed(false);
        });
    }

    // ------------------------------------------------------------------ cycle

    private void startCycle() {
        if (!active.get() || antiAfkRunning.get() || inFailback) return;
        if (!cycleRunning.compareAndSet(false, true)) return;
        scheduler.execute(this::runCycle);
    }

    private void runCycle() {
        if (!active.get()) { cycleRunning.set(false); return; }

        MinecraftClient client = MinecraftClient.getInstance();
        client.execute(() -> {
            if (client.player == null
                    || !active.get()
                    || antiAfkRunning.get()
                    || inFailback) {
                cycleRunning.set(false);
                return;
            }

            SellHelperConfig cfg = SellHelperConfig.get();
            PlayerInventory inv = client.player.getInventory();
            int selSlot = inv.selectedSlot;

            // 1. В руке
            ItemStack mainHand = inv.getStack(selSlot);
            if (isTarget(mainHand, cfg) && mainHand.getCount() >= cfg.amount) {
                handleSplit(selSlot, mainHand.getCount(), cfg);
                return;
            }

            // 2. Остальной хотбар
            for (int i = 0; i < 9; i++) {
                if (i == selSlot) continue;
                ItemStack s = inv.getStack(i);
                if (isTarget(s, cfg) && s.getCount() >= cfg.amount) {
                    final int slot = i;
                    final int count = s.getCount();
                    switchHotbarSlot(slot, () -> handleSplit(slot, count, cfg));
                    return;
                }
            }

            // 3. Основной инвентарь
            for (int i = 9; i <= 35; i++) {
                ItemStack s = inv.getStack(i);
                if (isTarget(s, cfg) && s.getCount() >= cfg.amount) {
                    int freeHotbar = findFreeHotbarSlot(inv);
                    if (freeHotbar >= 0) {
                        final int invSlot = i;
                        moveInvToHotbar(invSlot, freeHotbar, () -> {
                            cycleRunning.set(false);
                            startCycle();
                        });
                    } else {
                        doFailback();
                    }
                    return;
                }
            }

            doAllSold();
        });
    }

    // ------------------------------------------------------------------ split + sell

    private void handleSplit(int hotbarSlot, int count, SellHelperConfig cfg) {
        if (!active.get() || antiAfkRunning.get() || inFailback) {
            cycleRunning.set(false);
            return;
        }

        if (count == cfg.amount) {
            scheduleAfter(() -> doSell(SellHelperConfig.get()), rnd(100, 200));
            return;
        }

        openInventory(() -> splitStack(hotbarSlot, count, cfg.amount,
                () -> closeInventory(() -> doSell(SellHelperConfig.get()))));
    }

    private void splitStack(int hotbarSlot, int count, int amount, Runnable callback) {
        runOnMain(() -> {
            if (!active.get() || antiAfkRunning.get() || inFailback) {
                cycleRunning.set(false);
                return;
            }

            MinecraftClient client = MinecraftClient.getInstance();
            if (client.player == null
                    || !(client.currentScreen instanceof InventoryScreen)) {
                cycleRunning.set(false);
                return;
            }

            PlayerScreenHandler handler = client.player.playerScreenHandler;

            int emptySlot = -1;
            for (int i = 9; i <= 35; i++) {
                if (handler.slots.get(i).getStack().isEmpty()) {
                    emptySlot = i;
                    break;
                }
            }

            if (emptySlot == -1) {
                client.currentScreen.close();
                scheduleAfter(this::doFailback, rnd(150, 350));
                return;
            }

            int hotbarHandlerIdx = 36 + hotbarSlot;

            client.interactionManager.clickSlot(
                    handler.syncId, hotbarHandlerIdx, 0, SlotActionType.PICKUP, client.player);

            for (int i = 0; i < (count - amount); i++) {
                client.interactionManager.clickSlot(
                        handler.syncId, emptySlot, 1, SlotActionType.PICKUP, client.player);
            }

            client.interactionManager.clickSlot(
                    handler.syncId, hotbarHandlerIdx, 0, SlotActionType.PICKUP, client.player);

            // callback только если разделение реально выполнено
            scheduleAfter(callback, rnd(150, 300));
        });
    }

    private void doSell(SellHelperConfig cfg) {
        if (!active.get() || inFailback) return;

        if (antiAfkRunning.get()) {
            pendingAfkAction = () -> doSell(SellHelperConfig.get());
            return;
        }

        cancelSellCooldown();
        pendingAfkAction = () -> doSell(SellHelperConfig.get());

        runOnMain(() -> {
            MinecraftClient client = MinecraftClient.getInstance();
            if (client.player == null) return;
            client.player.networkHandler.sendChatCommand(
                    "ah sell " + SellHelperConfig.get().price);
        });

        sellCooldownTimer = scheduler.schedule(() -> {
            if (antiAfkRunning.get()) return;

            sellCooldownTimer = null;
            pendingAfkAction = null;
            cycleRunning.set(false);

            if (active.get() && !inFailback) {
                startCycle();
            }
        }, rnd(800, 1200), TimeUnit.MILLISECONDS);
    }

    // ------------------------------------------------------------------ inventory helpers

    private void openInventory(Runnable callback) {
        if (!active.get() || antiAfkRunning.get() || inFailback) {
            cycleRunning.set(false);
            return;
        }

        runOnMain(() -> {
            if (!active.get() || antiAfkRunning.get() || inFailback) return;
            MinecraftClient client = MinecraftClient.getInstance();
            if (client.player != null) {
                client.setScreen(new InventoryScreen(client.player));
            }
        });
        scheduleAfter(callback, rnd(200, 400));
    }

    private void closeInventory(Runnable callback) {
        closeAnyScreen();
        scheduleAfter(callback, rnd(150, 350));
    }

    private void closeAnyScreen() {
        runOnMain(() -> {
            MinecraftClient client = MinecraftClient.getInstance();
            if (client.currentScreen != null) {
                client.currentScreen.close();
            }
        });
    }

    private void switchHotbarSlot(int slot, Runnable callback) {
        if (!active.get() || antiAfkRunning.get() || inFailback) {
            cycleRunning.set(false);
            return;
        }

        runOnMain(() -> {
            MinecraftClient client = MinecraftClient.getInstance();
            if (client.player == null) return;
            client.player.getInventory().selectedSlot = slot;
            client.player.networkHandler.sendPacket(new UpdateSelectedSlotC2SPacket(slot));
        });
        scheduleAfter(callback, rnd(100, 200));
    }

    private void moveInvToHotbar(int invSlot, int hotbarSlot, Runnable callback) {
        openInventory(() -> {
            runOnMain(() -> {
                if (!active.get() || antiAfkRunning.get() || inFailback) {
                    cycleRunning.set(false);
                    return;
                }

                MinecraftClient client = MinecraftClient.getInstance();
                if (client.player == null
                        || !(client.currentScreen instanceof InventoryScreen)) {
                    cycleRunning.set(false);
                    return;
                }

                PlayerScreenHandler handler = client.player.playerScreenHandler;
                client.interactionManager.clickSlot(
                        handler.syncId, invSlot, 0, SlotActionType.PICKUP, client.player);
                client.interactionManager.clickSlot(
                        handler.syncId, 36 + hotbarSlot, 0, SlotActionType.PICKUP, client.player);

                scheduleAfter(() -> closeInventory(callback), rnd(100, 300));
            });
        });
    }

    // ------------------------------------------------------------------ failback

    private void doFailback() {
        if (active.get() && !inFailback) {
            cancelSellCooldown();
            pendingAfkAction = null;
            cycleRunning.set(false);
            inFailback = true;
            startFailbackTimer();
        }
    }

    private void startFailbackTimer() {
        stopReselTimer();
        doResell();
        resellTimer = scheduler.scheduleAtFixedRate(
                this::doResell, 63, 63, TimeUnit.SECONDS);
    }

    private void doResell() {
        if (!active.get() || !inFailback) return;

        if (antiAfkRunning.get()) {
            pendingAfkAction = this::doResell;
            return;
        }

        pendingAfkAction = this::doResell;
        SellHelperConfig cfg = SellHelperConfig.get();

        if (cfg.ahResell == 1) {
            runOnMain(() -> {
                MinecraftClient client = MinecraftClient.getInstance();
                if (client.player != null && active.get() && inFailback) {
                    client.player.networkHandler.sendChatCommand("ah resell");
                }
            });
        } else {
            runOnMain(() -> {
                MinecraftClient client = MinecraftClient.getInstance();
                if (client.player != null && active.get() && inFailback) {
                    client.player.networkHandler.sendChatCommand("ah");
                }
            });

            waitForScreenThenClick(RESELL_GUI_SLOT_1, 10, () ->
                    waitForScreenThenClick(RESELL_GUI_SLOT_2, 10, () ->
                            scheduleAfter(() -> closeInventory(() -> {}), rnd(200, 400))
                    )
            );
        }
    }

    private void waitForScreenThenClick(int slot, int retriesLeft, Runnable callback) {
        scheduleAfter(() -> {
            if (!active.get() || antiAfkRunning.get() || !inFailback) {
                return;
            }

            MinecraftClient client = MinecraftClient.getInstance();
            boolean[] clicked = {false};

            client.execute(() -> {
                if (client.currentScreen instanceof HandledScreen<?> screen) {
                    ScreenHandler handler = screen.getScreenHandler();
                    if (handler.slots.size() > slot) {
                        client.interactionManager.clickSlot(
                                handler.syncId, slot, 0, SlotActionType.PICKUP, client.player);
                        clicked[0] = true;
                    }
                }
            });

            scheduleAfter(() -> {
                if (!active.get() || antiAfkRunning.get() || !inFailback) {
                    return;
                }

                if (clicked[0] || retriesLeft <= 0) {
                    callback.run();
                } else {
                    waitForScreenThenClick(slot, retriesLeft - 1, callback);
                }
            }, 100);
        }, 200);
    }

    // ------------------------------------------------------------------ all sold

    private void doAllSold() {
        active.set(false);
        cycleRunning.set(false);
        inFailback = false;
        pendingAfkAction = null;

        cancelSellCooldown();
        stopReselTimer();

        new Thread(this::sendSystemNotification, "SellHelper-Notify").start();
    }

    private void sendSystemNotification() {
        if (!SystemTray.isSupported()) return;

        try {
            SystemTray tray = SystemTray.getSystemTray();
            BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
            TrayIcon icon = new TrayIcon(img, "SellHelper");
            icon.setImageAutoSize(true);
            tray.add(icon);
            icon.displayMessage(
                    "SellHelper",
                    "Все товары проданы! \uD83C\uDF89",
                    TrayIcon.MessageType.INFO
            );
            Thread.sleep(8_000);
            tray.remove(icon);
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------------ anti-AFK

    private void startAntiAfk() {
        Thread t = new Thread(() -> {
            MinecraftClient client = MinecraftClient.getInstance();

            try {
                if (!active.get()) return;

                double[] startPos = new double[2];
                AtomicBoolean started = new AtomicBoolean(false);

                CountDownLatch latch = new CountDownLatch(1);
                client.execute(() -> {
                    if (!active.get()) {
                        latch.countDown();
                        return;
                    }

                    if (client.currentScreen != null) {
                        client.currentScreen.close();
                    }

                    if (client.player != null) {
                        startPos[0] = client.player.getX();
                        startPos[1] = client.player.getZ();
                        client.options.forwardKey.setPressed(true);
                        started.set(true);
                    }
                    latch.countDown();
                });
                latch.await(1, TimeUnit.SECONDS);

                if (!started.get() || !active.get()) return;

                waitForDistance(client, startPos, 2.0, true, 2000);

                if (!active.get()) return;

                CountDownLatch releaseForward = new CountDownLatch(1);
                client.execute(() -> {
                    client.options.forwardKey.setPressed(false);
                    if (active.get()) {
                        client.options.backKey.setPressed(true);
                    }
                    releaseForward.countDown();
                });
                releaseForward.await(1, TimeUnit.SECONDS);

                if (!active.get()) return;

                waitForDistance(client, startPos, 0.3, false, 2000);

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                CountDownLatch latch = new CountDownLatch(1);
                client.execute(() -> {
                    client.options.forwardKey.setPressed(false);
                    client.options.backKey.setPressed(false);
                    latch.countDown();
                });

                try {
                    latch.await(1, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }

                antiAfkRunning.set(false);

                if (antiAfkThread == Thread.currentThread()) {
                    antiAfkThread = null;
                }

                Runnable action = pendingAfkAction;
                pendingAfkAction = null;

                if (active.get()) {
                    // сбрасываем цикл, чтобы гарантированно перезапустить
                    cycleRunning.set(false);

                    if (action != null) {
                        scheduleAfter(action, rnd(200, 400));
                    } else if (inFailback) {
                        scheduleAfter(this::doResell, rnd(200, 400));
                    } else {
                        scheduleAfter(this::startCycle, rnd(200, 400));
                    }
                }
            }
        }, "SellHelper-AntiAFK");

        antiAfkThread = t;
        t.start();
    }

    private void waitForDistance(MinecraftClient client, double[] startPos,
                                 double target, boolean atLeast, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;

        while (System.currentTimeMillis() < deadline) {
            if (!active.get()) return;

            Thread.sleep(50);

            double[] dist = {-1};
            CountDownLatch latch = new CountDownLatch(1);

            client.execute(() -> {
                if (client.player != null) {
                    double dx = client.player.getX() - startPos[0];
                    double dz = client.player.getZ() - startPos[1];
                    dist[0] = Math.sqrt(dx * dx + dz * dz);
                }
                latch.countDown();
            });

            latch.await(500, TimeUnit.MILLISECONDS);

            if (dist[0] < 0) continue;

            boolean reached = atLeast ? (dist[0] >= target) : (dist[0] <= target);
            if (reached) return;
        }
    }

    // ------------------------------------------------------------------ utilities

    private void cancelSellCooldown() {
        ScheduledFuture<?> t = sellCooldownTimer;
        if (t != null) {
            t.cancel(false);
            sellCooldownTimer = null;
        }
    }

    private void stopReselTimer() {
        ScheduledFuture<?> t = resellTimer;
        if (t != null) {
            t.cancel(false);
            resellTimer = null;
        }
    }

    private boolean isTarget(ItemStack stack, SellHelperConfig cfg) {
        if (stack.isEmpty()) return false;
        Identifier id = Registries.ITEM.getId(stack.getItem());
        return id.toString().equals(cfg.itemId);
    }

    private int findFreeHotbarSlot(PlayerInventory inv) {
        for (int i = 0; i < 9; i++) {
            if (inv.getStack(i).isEmpty()) return i;
        }
        return -1;
    }

    private void runOnMain(Runnable task) {
        MinecraftClient.getInstance().execute(task);
    }

    private void scheduleAfter(Runnable task, long delayMs) {
        scheduler.schedule(task, delayMs, TimeUnit.MILLISECONDS);
    }

    private long rnd(long min, long max) {
        return min + ThreadLocalRandom.current().nextLong(max - min + 1);
    }
}
