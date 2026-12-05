package dev.vibe.inventory;

import dev.vibe.Vibe;
import dev.vibe.module.impl.world.InventoryManagerModule;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.inventory.GuiInventory;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.network.play.client.C16PacketClientStatus;

/**
 * A bounded player-inventory session. A hidden session only sends the
 * one-time vanilla inventory notification. It can also skip the closing
 * notification: the server answers C0DPacketCloseWindow with
 * Container.onContainerClosed(), which throws whatever is still on its
 * cursor (the in-flight item) on the ground.
 */
public final class PlayerInventorySession implements AutoCloseable {
    private static PlayerInventorySession active;
    private final Minecraft mc = Minecraft.getMinecraft();
    private final ContainerClickDispatcher owner;
    private EntityPlayerSP player;
    private Object world;
    private GuiScreen openedScreen;
    private boolean spoofed;
    private boolean closeSpoofed = true;
    private EntityPlayerSP notifiedPlayer;
    private Object notifiedWorld;
    public PlayerInventorySession(ContainerClickDispatcher owner) { this.owner = owner; }
    public boolean open(String mode) { return open(mode, false); }
    public boolean open(String mode, boolean allowCarried) { return open(mode, allowCarried, true); }
    /**
     * @param closeSpoofed whether a hidden session sends the vanilla close
     *                     notification when it ends. Sorting must not: the
     *                     server answers it with
     *                     Container.onContainerClosed(), dropping whatever
     *                     is still on its cursor.
     */
    public boolean open(String mode, boolean allowCarried, boolean closeSpoofed) {
        this.closeSpoofed = closeSpoofed;
        if (active == this) return valid();
        if (active != null) { if (!active.valid()) active.close(); else return false; }
        if (mc.thePlayer == null || mc.theWorld == null || mc.thePlayer.openContainer != mc.thePlayer.inventoryContainer
                || (!allowCarried && mc.thePlayer.inventory.getItemStack() != null)
                || (mc.currentScreen != null && !(mc.currentScreen instanceof GuiInventory))) return false;
        InventoryManagerModule manager = Vibe.getInstance() == null ? null : Vibe.getInstance().getModuleManager().getModule(InventoryManagerModule.class);
        if (manager != null && manager.isEnabled() && manager.hasPendingInteraction()&&!manager.ownsDispatcher(owner)) return false;
        if (mode.equals("Inventory Only") && !(mc.currentScreen instanceof GuiInventory)) return false;
        player = mc.thePlayer; world = mc.theWorld;
        if (!(mc.currentScreen instanceof GuiInventory)) {
            // The inventory window (id 0) is always open on the server, so
            // the notification is cosmetic and only needs to be sent once per
            // connection. Sending it periodically (or closing the window)
            // would make the server drop the carried stack.
            if (notifiedPlayer != player || notifiedWorld != world) {
                player.sendQueue.addToSendQueue(new C16PacketClientStatus(C16PacketClientStatus.EnumState.OPEN_INVENTORY_ACHIEVEMENT));
                notifiedPlayer = player; notifiedWorld = world;
            }
            if (mode.equals("Open Inventory")) {
                openedScreen = new GuiInventory(player); mc.displayGuiScreen(openedScreen);
            } else spoofed = true;
        }
        active = this; return true;
    }
    public boolean valid() {
        return active == this && mc == Minecraft.getMinecraft() && player == mc.thePlayer && world == mc.theWorld
                && player.openContainer == player.inventoryContainer
                && (spoofed ? mc.currentScreen == null : mc.currentScreen instanceof GuiInventory)
                && (openedScreen == null || mc.currentScreen == openedScreen);
    }
    public static boolean isBusy() {
        if (active != null && !active.valid()) active.close();
        return active != null;
    }
    static boolean owns(ContainerClickDispatcher dispatcher) {
        return isBusy() && active.owner == dispatcher;
    }
    @Override public void close() {
        if (active != this) return;
        // A spoofed session never opened a window; closing it would make the
        // server run Container.onContainerClosed(), dropping its cursor stack.
        boolean closeWindow = valid() && player.inventory.getItemStack() == null
                && (openedScreen != null || (spoofed && closeSpoofed));
        active = null;
        if (closeWindow) player.closeScreen();
        player = null; world = null; openedScreen = null; spoofed = false; closeSpoofed = true;
    }
}
