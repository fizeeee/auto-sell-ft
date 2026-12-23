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
 *
 * All Minecraft API calls are dispatched to the main thread via client.execute().
 * Delays between actions are scheduled on a dedicated single-threaded executor
 * using ThreadLocalRandom values to mimic human timing.
 *
 * Slot index mapping inside PlayerScreenHandler (InventoryScreen):
 *   0        = crafting result
 *   1–4      = crafting grid
 *   5–8      = armour
 *   9–35     = main inventory rows
 *   36–44    = hotbar (PlayerInventory.main[0–8])
 *   45       = off-hand
 */
public class SellHelperLogic {

    /** Точный текст, который присылает сервер, когда игрок в AFK-режиме. */
    private static final String AFK_MESSAGE = "данная команда недоступна в режиме afk";

    // ------------------------------------------------------------------ state

    private final AtomicBoolean active       = new AtomicBoolean(false);
    private final AtomicBoolean cycleRunning = new AtomicBoolean(false);

    /** True while we're waiting for a purchase after AH slots are full. */
    private volatile boolean inFailback = false;

    private volatile ScheduledFuture<?> resellTimer = null;

    /** Защита от повторного запуска анти-АФК, пока идёт движение. */
    private final AtomicBoolean antiAfkRunning = new AtomicBoolean(false);

    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "SellHelper-Scheduler");
                t.setDaemon(true);
                return t;
            });

    // ----------------------------------------------------------- public API

    public void toggle() {
        if (active.get()) deactivate();
        else              activate();
    }

    public boolean isActive() {
        return active.get();
    }

    /** Called by ClientReceiveMessageEvents when a chat line arrives. */
    public void onChatMessage(String message) {
        // Сервер сообщает, что мы в AFK → отходим вперёд на 2 блока и возвращаемся
        if (message.toLowerCase(Locale.ROOT).contains(AFK_MESSAGE)) {
            if (active.get() && antiAfkRunning.compareAndSet(false, true)) {
                startAntiAfk();
            }
            return;
        }

        // Server AH-full response → enter failback, start resell timer
        if (message.contains("oсвободите хранилище") || message.contains("арендуйте больше слотов на /ah rent!")) {
            if (active.get() && !inFailback) {
                inFailback = true;
                // cycleRunning will be cleared by the post-sell callback; start timer now
                startFailbackTimer();
            }
            return;
        }

        // Successful purchase → exit failback, resume selling
        if (message.contains("У Вас купили") && message.contains("на /ah")) {
            stopReselTimer();
            inFailback = false;
            if (active.get()) {
                // startCycle() is a no-op if cycle is already running
                scheduleAfter(this::startCycle, rnd(300, 600));
            }
        }
    }

    // --------------------------------------------------------- activation

    private void activate() {
        if (active.compareAndSet(false, true)) {
            startCycle();
        }
    }

    private void deactivate() {
        active.set(false);
        cycleRunning.set(false);
        inFailback = false;
        stopReselTimer();
    }

    // ------------------------------------------------------ cycle entry point

    private void startCycle() {
        if (!active.get()) return;
        if (!cycleRunning.compareAndSet(false, true)) return;
        scheduler.execute(this::runCycle);
    }

    /**
     * Main cycle logic — always dispatched to the game's main thread so that
     * inventory reads are thread-safe.
     */
    private void runCycle() {
        if (!active.get()) { cycleRunning.set(false); return; }

        MinecraftClient client = MinecraftClient.getInstance();
        client.execute(() -> {
            if (client.player == null || !active.get()) {
                cycleRunning.set(false);
                return;
            }

            SellHelperConfig cfg      = SellHelperConfig.get();
            PlayerInventory   inv     = client.player.getInventory();
            int               selSlot = inv.selectedSlot;

            // ── Step 1: main hand ──────────────────────────────────────────
            ItemStack mainHand = inv.getStack(selSlot);
            if (isTarget(mainHand, cfg) && mainHand.getCount() >= cfg.amount) {
                handleSplit(selSlot, mainHand.getCount(), cfg);
                return;
            }

            // ── Step 2: rest of hotbar ─────────────────────────────────────
            for (int i = 0; i < 9; i++) {
                if (i == selSlot) continue;
                ItemStack s = inv.getStack(i);
                if (isTarget(s, cfg) && s.getCount() >= cfg.amount) {
                    final int slot  = i;
                    final int count = s.getCount();
                    switchHotbarSlot(slot, () -> handleSplit(slot, count, cfg));
                    return;
                }
            }

            // ── Step 3: main inventory (slots 9–35) ────────────────────────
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
                        doFailback(cfg);
                    }
                    return;
                }
            }

            // ── No item found anywhere ─────────────────────────────────────
            doAllSold();
        });
    }

    // --------------------------------------------------- split + sell

    /**
     * If the hotbar slot has exactly cfg.amount items → sell immediately.
     * If it has more → open inventory, split, close, sell.
     */
    private void handleSplit(int hotbarSlot, int count, SellHelperConfig cfg) {
        if (count == cfg.amount) {
            scheduleAfter(() -> doSell(cfg), rnd(100, 200));
            return;
        }
        // count > cfg.amount
        openInventory(() -> splitStack(hotbarSlot, count, cfg.amount,
                () -> closeInventory(() -> doSell(cfg))));
    }

    /**
     * Performs the actual slot-click sequence to leave exactly {@code amount}
     * items in the hotbar slot and move the excess to an empty inventory slot.
     *
     * Algorithm (all clicks in one main-thread callback):
     *   1. Left-click hotbar slot  → cursor picks up all C items
     *   2. Right-click empty slot (C − amount) times → drops one item per click
     *   3. Left-click hotbar slot  → places remaining 'amount' items back
     */
    private void splitStack(int hotbarSlot, int count, int amount, Runnable callback) {
        runOnMain(() -> {
            MinecraftClient client = MinecraftClient.getInstance();
            if (client.player == null || !(client.currentScreen instanceof InventoryScreen)) {
                cycleRunning.set(false);
                return;
            }

            PlayerScreenHandler handler = client.player.playerScreenHandler;

            // Find first empty slot in main inventory (handler indices 9–35)
            int emptySlot = -1;
            for (int i = 9; i <= 35; i++) {
                if (handler.slots.get(i).getStack().isEmpty()) {
                    emptySlot = i;
                    break;
                }
            }

            if (emptySlot == -1) {
                // No room → failback
                client.currentScreen.close();
                SellHelperConfig cfg = SellHelperConfig.get();
                scheduleAfter(() -> doFailback(cfg), rnd(150, 350));
                return;
            }

            int hotbarHandlerIdx = 36 + hotbarSlot;

            // 1. Pick up all items from hotbar slot
            client.interactionManager.clickSlot(
                    handler.syncId, hotbarHandlerIdx, 0, SlotActionType.PICKUP, client.player);

            // 2. Drop excess one-by-one into the empty slot
            for (int i = 0; i < (count - amount); i++) {
                client.interactionManager.clickSlot(
                        handler.syncId, emptySlot, 1, SlotActionType.PICKUP, client.player);
            }

            // 3. Place 'amount' items back in hotbar slot
            client.interactionManager.clickSlot(
                    handler.syncId, hotbarHandlerIdx, 0, SlotActionType.PICKUP, client.player);
        });

        scheduleAfter(callback, rnd(150, 300));
    }

    // --------------------------------------------------- sell

    private void doSell(SellHelperConfig cfg) {
        runOnMain(() -> {
            MinecraftClient client = MinecraftClient.getInstance();
            if (client.player == null) return;
            client.player.networkHandler.sendChatCommand("ah sell " + cfg.price);
        });
        // After the sell delay: if the server hasn't flagged AH-full AND
        // anti-AFK isn't currently running → immediately sell the next item
        scheduleAfter(() -> {
            cycleRunning.set(false);
            if (active.get() && !inFailback && !antiAfkRunning.get()) {
                startCycle();
            }
        }, rnd(800, 1200));
    }

    // --------------------------------------------------- inventory helpers

    private void openInventory(Runnable callback) {
        runOnMain(() -> {
            MinecraftClient client = MinecraftClient.getInstance();
            if (client.player != null) {
                client.setScreen(new InventoryScreen(client.player));
            }
        });
        scheduleAfter(callback, rnd(200, 400));
    }

    private void closeInventory(Runnable callback) {
        runOnMain(() -> {
            MinecraftClient client = MinecraftClient.getInstance();
            if (client.currentScreen != null) {
                client.currentScreen.close();
            }
        });
        scheduleAfter(callback, rnd(150, 350));
    }

    private void switchHotbarSlot(int slot, Runnable callback) {
        runOnMain(() -> {
            MinecraftClient client = MinecraftClient.getInstance();
            if (client.player == null) return;
            client.player.getInventory().selectedSlot = slot;
            client.player.networkHandler.sendPacket(new UpdateSelectedSlotC2SPacket(slot));
        });
        scheduleAfter(callback, rnd(100, 200));
    }

    /**
     * Opens inventory, moves item from main-inventory slot to a hotbar slot,
     * then closes the inventory.  Uses two left-clicks: pick up from invSlot,
     * place in hotbar slot.
     */
    private void moveInvToHotbar(int invSlot, int hotbarSlot, Runnable callback) {
        openInventory(() -> {
            runOnMain(() -> {
                MinecraftClient client = MinecraftClient.getInstance();
                if (client.player == null || !(client.currentScreen instanceof InventoryScreen)) {
                    cycleRunning.set(false);
                    return;
                }
                PlayerScreenHandler handler = client.player.playerScreenHandler;
                // invSlot 9–35 maps directly to handler index 9–35
                client.interactionManager.clickSlot(
                        handler.syncId, invSlot, 0, SlotActionType.PICKUP, client.player);
                // hotbarSlot 0–8 maps to handler index 36–44
                client.interactionManager.clickSlot(
                        handler.syncId, 36 + hotbarSlot, 0, SlotActionType.PICKUP, client.player);
            });
            scheduleAfter(() -> closeInventory(callback), rnd(100, 300));
        });
    }

    // --------------------------------------------------- failback

    private void doFailback(SellHelperConfig cfg) {
        // Physical hotbar-full fallback (no free slot to move items into).
        // Behaves the same as AH-full: stop selling, start resell timer.
        if (active.get() && !inFailback) {
            inFailback = true;
            cycleRunning.set(false);
            startFailbackTimer();
        }
    }

    /** Sends /ah resell immediately and then every 63 s. */
    private void startFailbackTimer() {
        stopReselTimer();
        doResell();
        resellTimer = scheduler.scheduleAtFixedRate(this::doResell, 63, 63, TimeUnit.SECONDS);
    }

    /**
     * Resell action — two modes controlled by {@code SellHelperConfig.ahResell}:
     *   1 = send {@code /ah resell} directly (default)
     *   0 = open {@code /ah} GUI → click slot 46 → wait → click slot 52 → close
     *
     * Mode 0 uses waitForScreenThenClick() to retry every 200ms until the
     * server-side GUI is actually open, avoiding silent misses due to latency.
     */
    private void doResell() {
        if (!active.get()) return;
        SellHelperConfig cfg = SellHelperConfig.get();

        if (cfg.ahResell == 1) {
            runOnMain(() -> {
                MinecraftClient client = MinecraftClient.getInstance();
                if (client.player != null && active.get()) {
                    client.player.networkHandler.sendChatCommand("ah resell");
                }
            });
        } else {
            // Step 1: open /ah
            runOnMain(() -> {
                MinecraftClient client = MinecraftClient.getInstance();
                if (client.player != null && active.get()) {
                    client.player.networkHandler.sendChatCommand("ah");
                }
            });
            // Step 2: wait for GUI to open, then click slot 46
            waitForScreenThenClick(46, 10, () ->
                // Step 3: wait for next screen (resell confirm), then click slot 52
                waitForScreenThenClick(52, 10, () ->
                    // Step 4: close
                    scheduleAfter(() -> closeInventory(() -> {}), rnd(200, 400))
                )
            );
        }
    }

    /**
     * Polls every 200ms (up to {@code retriesLeft} times) until a
     * {@link HandledScreen} with enough slots is open, then clicks {@code slot}.
     * Calls {@code callback} afterwards regardless.
     */
    private void waitForScreenThenClick(int slot, int retriesLeft, Runnable callback) {
        scheduleAfter(() -> {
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
            // Give the main thread a moment to process the click result
            scheduleAfter(() -> {
                if (clicked[0] || retriesLeft <= 0) {
                    callback.run();
                } else {
                    waitForScreenThenClick(slot, retriesLeft - 1, callback);
                }
            }, 100);
        }, 200);
    }

    // --------------------------------------------------- all sold

    private void doAllSold() {
        active.set(false);
        cycleRunning.set(false);
        stopReselTimer();
        scheduler.execute(this::sendSystemNotification);
    }

    private void sendSystemNotification() {
        if (!SystemTray.isSupported()) return;
        try {
            SystemTray tray = SystemTray.getSystemTray();
            BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
            TrayIcon icon = new TrayIcon(img, "SellHelper");
            icon.setImageAutoSize(true);
            tray.add(icon);
            icon.displayMessage("SellHelper", "Все товары проданы! \uD83C\uDF89", TrayIcon.MessageType.INFO);
            Thread.sleep(8_000);
            tray.remove(icon);
        } catch (Exception ignored) {
        }
    }

    // --------------------------------------------------- anti-AFK

    /**
     * Анти-АФК: запоминает стартовую позицию, зажимает "вперёд",
     * ждёт смещения ~2 блока, затем зажимает "назад" и ждёт возврата.
     * Выполняется в отдельном потоке, чтобы не блокировать планировщик.
     *
     * После завершения (в finally) клавиши гарантированно отпускаются,
     * флаг antiAfkRunning сбрасывается, и цикл продаж возобновляется.
     */
    private void startAntiAfk() {
        new Thread(() -> {
            MinecraftClient client = MinecraftClient.getInstance();
            try {
                double[] startPos = new double[2];
                AtomicBoolean started = new AtomicBoolean(false);

                // 1. Запоминаем старт и зажимаем "вперёд"
                CountDownLatch latch = new CountDownLatch(1);
                client.execute(() -> {
                    if (client.player != null) {
                        startPos[0] = client.player.getX();
                        startPos[1] = client.player.getZ();
                        client.options.forwardKey.setPressed(true);
                        started.set(true);
                    }
                    latch.countDown();
                });
                latch.await(1, TimeUnit.SECONDS);

                // Если игрок так и не появился — выходим, finally отпустит клавиши
                if (!started.get()) return;

                // 2. Ждём смещения ~2 блока вперёд (или таймаут 2 с)
                waitForDistance(client, startPos, 2.0, true, 2000);

                // 3. Отпускаем "вперёд", зажимаем "назад"
                CountDownLatch releaseForward = new CountDownLatch(1);
                client.execute(() -> {
                    client.options.forwardKey.setPressed(false);
                    client.options.backKey.setPressed(true);
                    releaseForward.countDown();
                });
                releaseForward.await(1, TimeUnit.SECONDS);

                // 4. Ждём возврата к старту (или таймаут 2 с)
                waitForDistance(client, startPos, 0.3, false, 2000);

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                // Отпускаем все клавиши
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

                // Сбрасываем флаг анти-АФК
                antiAfkRunning.set(false);

                // Возобновляем цикл продаж, если мод всё ещё активен и не в failback.
                // Это гарантирует, что после анти-АФК продажи продолжатся, даже если
                // doSell-callback был пропущен из-за флага antiAfkRunning.
                if (active.get() && !inFailback) {
                    scheduleAfter(this::startCycle, rnd(200, 400));
                }
            }
        }, "SellHelper-AntiAFK").start();
    }

    /**
     * Полинг позиции игрока раз в 50 мс, пока не достигнем target
     * (atLeast=true → расстояние >= target, atLeast=false → <= target)
     * или не истечёт timeoutMs.
     */
    private void waitForDistance(MinecraftClient client, double[] startPos,
                                 double target, boolean atLeast, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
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

            if (dist[0] < 0) continue; // не удалось прочитать позицию — пробуем ещё раз
            boolean reached = atLeast ? (dist[0] >= target) : (dist[0] <= target);
            if (reached) return;
        }
    }

    // --------------------------------------------------- utilities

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

    /** Returns a random long in [min, max]. */
    private long rnd(long min, long max) {
        return min + ThreadLocalRandom.current().nextLong(max - min + 1);
    }
}
