package dev.vibe.inventory;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.inventory.Container;
import org.lwjgl.input.Mouse;
import java.util.function.LongSupplier;

/**
 * One normal PlayerController window interaction at a time.
 *
 * This deliberately routes every action through {@code windowClick}, the
 * same controller method used by a real inventory click. It validates the
 * live window/slot before every send, and permits no more than one started
 * interaction per client tick; the matching "put" of a pickup may ride along
 * in that same tick so a stack is never left on the cursor. Modules retain
 * their existing action choice; this class only serialises the resulting
 * vanilla UI interaction.
 */
public final class ContainerClickDispatcher {
    private final Minecraft minecraft = Minecraft.getMinecraft();
    private final LongSupplier clock;
    public ContainerClickDispatcher() { this(System::currentTimeMillis); }
    public ContainerClickDispatcher(LongSupplier clock) { this.clock = clock; }
    private long nextAllowed;
    private int activeWindow = -1;
    private int lastDispatchTick = Integer.MIN_VALUE;
    private int settleUntilTick = Integer.MIN_VALUE;
    private int burstTick = Integer.MIN_VALUE;
    private int burstWindow = -1;
    private static Object sharedPlayer;
    private static long sharedNext;
    private static int sharedTick = Integer.MIN_VALUE, sharedSettle = Integer.MIN_VALUE;

    public boolean click(Container container, int slot, int button, int mode, long delayMs) {
        net.minecraft.item.ItemStack carried = minecraft.thePlayer == null ? null : minecraft.thePlayer.inventory.getItemStack();
        boolean dropCarried = CursorClicks.dropsCarried(slot, button, mode, carried);
        if (container == null || minecraft.thePlayer == null || minecraft.playerController == null
                || (!dropCarried && (slot < 0 || slot >= container.inventorySlots.size()))
                || (!(minecraft.currentScreen instanceof GuiContainer) && !PlayerInventorySession.owns(this))
                || minecraft.thePlayer.openContainer != container
                || container.windowId != minecraft.thePlayer.openContainer.windowId) {
            reset();
            return false;
        }
        if (PlayerInventorySession.isBusy() && !PlayerInventorySession.owns(this)) return false;
        // Shift-click, drop, number-swap and an occupied-slot left click all
        // take a slot's item while the cursor is already holding one.
        // Clicking off the window only throws the stack already in hand.
        if (!CursorClicks.allowed(container, slot, button, mode, carried)) return false;
        // Do not interleave an automated controller call with a real mouse
        // click.  Vanilla itself serializes GUI actions on the input pass;
        // waiting here lets the user's click fully settle first.
        if (Mouse.isCreated() && (Mouse.isButtonDown(0) || Mouse.isButtonDown(1))) {
            return false;
        }
        if (!isSupportedVanillaClick(button, mode)) {
            return false;
        }
        long now = clock.getAsLong();
        int tick = minecraft.thePlayer.ticksExisted;
        if (sharedPlayer != minecraft.thePlayer) {
            sharedPlayer = minecraft.thePlayer; sharedNext = 0; sharedTick = sharedSettle = Integer.MIN_VALUE;
        }
        if (activeWindow != -1 && activeWindow != container.windowId) {
            // The carried stack/transaction state belongs to the previous GUI.
            reset();
        }
        if (now < nextAllowed || lastDispatchTick == tick || tick < settleUntilTick
                || sharedTick == tick || tick < sharedSettle) return false;
        activeWindow = container.windowId;
        minecraft.playerController.windowClick(container.windowId, slot, button, mode, minecraft.thePlayer);
        lastDispatchTick = tick;
        // Let the normal GUI/container state settle before a subsequent
        // click. This does not synthesize packets: it simply spaces calls to
        // the same PlayerController method vanilla uses for UI interaction.
        nextAllowed = now + Math.max(0L, delayMs);
        settleUntilTick = tick + 1;
        sharedNext = nextAllowed; sharedTick = tick; sharedSettle = settleUntilTick;
        burstTick = tick; burstWindow = container.windowId;
        return true;
    }

    /**
     * A second click that completes the pickup begun earlier in this same
     * client tick. The window, slot and carried-stack checks still apply; only
     * the one-interaction-per-tick pacing is skipped. Pickup and put must not
     * span ticks: a real mouse click, a screen close or a container switch in
     * between would strand the stack on the cursor (and vanilla discards the
     * cursor stack when the GUI closes).
     */
    public boolean clickFollowUp(Container container, int slot, int button, int mode, long delayMs) {
        if (minecraft.thePlayer == null || minecraft.playerController == null || container == null
                || slot < 0 || slot >= container.inventorySlots.size()
                || minecraft.thePlayer.openContainer != container
                || container.windowId != minecraft.thePlayer.openContainer.windowId
                || (!(minecraft.currentScreen instanceof GuiContainer) && !PlayerInventorySession.owns(this))
                || !isSupportedVanillaClick(button, mode)) {
            return false;
        }
        if (PlayerInventorySession.isBusy() && !PlayerInventorySession.owns(this)) return false;
        int tick = minecraft.thePlayer.ticksExisted;
        if (burstTick != tick || burstWindow != container.windowId) return false;
        // Only the plain place that closes a pickup may ride along.
        if (mode != 0 || button != 0) return false;
        if (!CursorClicks.allowed(container, slot, button, mode, minecraft.thePlayer.inventory.getItemStack())) return false;
        burstTick = Integer.MIN_VALUE;
        minecraft.playerController.windowClick(container.windowId, slot, button, mode, minecraft.thePlayer);
        nextAllowed = clock.getAsLong() + Math.max(0L, delayMs);
        sharedNext = nextAllowed;
        return true;
    }

    /**
     * Left-clicks an occupied slot while the cursor holds a stack. Vanilla
     * swaps the two stacks. Needed when the inventory is full: the held stack
     * has to go somewhere, and only a swap can free a slot while carrying.
     */
    public boolean clickSwap(Container container, int slot, long delayMs) {
        if (container == null || minecraft.thePlayer == null || minecraft.playerController == null
                || slot < 0 || slot >= container.inventorySlots.size()
                || minecraft.thePlayer.openContainer != container
                || container.windowId != minecraft.thePlayer.openContainer.windowId
                || (!(minecraft.currentScreen instanceof GuiContainer) && !PlayerInventorySession.owns(this))) {
            reset();
            return false;
        }
        if (PlayerInventorySession.isBusy() && !PlayerInventorySession.owns(this)) return false;
        if (Mouse.isCreated() && (Mouse.isButtonDown(0) || Mouse.isButtonDown(1))) return false;
        if (minecraft.thePlayer.inventory.getItemStack() == null) { reset(); return false; }
        net.minecraft.inventory.Slot target = container.getSlot(slot);
        if (target == null || !target.getHasStack() || !target.canTakeStack(minecraft.thePlayer)) return false;
        if (!gate(container)) return false;
        send(container, slot, 0, 0, delayMs);
        return true;
    }

    /**
     * Clicks outside the window: vanilla drops the whole stack held on the
     * cursor. No slot is touched, so no unprotected item can be lost here.
     */
    public boolean clickDropHeld(Container container, long delayMs) {
        if (container == null || minecraft.thePlayer == null || minecraft.playerController == null
                || minecraft.thePlayer.openContainer != container
                || container.windowId != minecraft.thePlayer.openContainer.windowId
                || (!(minecraft.currentScreen instanceof GuiContainer) && !PlayerInventorySession.owns(this))) {
            reset();
            return false;
        }
        if (PlayerInventorySession.isBusy() && !PlayerInventorySession.owns(this)) return false;
        if (Mouse.isCreated() && (Mouse.isButtonDown(0) || Mouse.isButtonDown(1))) return false;
        if (minecraft.thePlayer.inventory.getItemStack() == null) { reset(); return false; }
        if (!gate(container)) return false;
        send(container, -999, 0, 0, delayMs);
        return true;
    }

    private boolean gate(Container container) {
        if (sharedPlayer != minecraft.thePlayer) {
            sharedPlayer = minecraft.thePlayer; sharedNext = 0; sharedTick = sharedSettle = Integer.MIN_VALUE;
        }
        if (activeWindow != -1 && activeWindow != container.windowId) reset();
        int tick = minecraft.thePlayer.ticksExisted;
        long now = clock.getAsLong();
        return !(now < nextAllowed || lastDispatchTick == tick || tick < settleUntilTick
                || sharedTick == tick || tick < sharedSettle);
    }

    private void send(Container container, int slot, int button, int mode, long delayMs) {
        long now = clock.getAsLong();
        int tick = minecraft.thePlayer.ticksExisted;
        activeWindow = container.windowId;
        minecraft.playerController.windowClick(container.windowId, slot, button, mode, minecraft.thePlayer);
        lastDispatchTick = tick;
        nextAllowed = now + Math.max(0L, delayMs);
        settleUntilTick = tick + 1;
        sharedNext = nextAllowed; sharedTick = tick; sharedSettle = settleUntilTick;
        burstTick = Integer.MIN_VALUE;
    }

    private boolean isSupportedVanillaClick(int button, int mode) {
        if (mode == 0 || mode == 1) {
            return button == 0 || button == 1;
        }
        if (mode == 2) {
            return button >= 0 && button <= 8;
        }
        return mode == 4 && (button == 0 || button == 1);
    }

    public void reset() {
        activeWindow = -1;
        nextAllowed = 0L;
        lastDispatchTick = Integer.MIN_VALUE;
        settleUntilTick = Integer.MIN_VALUE;
        burstTick = Integer.MIN_VALUE;
        burstWindow = -1;
    }
}
