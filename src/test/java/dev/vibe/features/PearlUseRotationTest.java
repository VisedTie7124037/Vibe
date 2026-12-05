package dev.vibe.features;

import dev.vibe.combat.ProjectileFixture;
import dev.vibe.module.impl.movement.MoveFixModule;
import dev.vibe.path.PathTestFixture;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.network.Packet;
import net.minecraft.network.play.client.C03PacketPlayer;
import org.junit.Test;
import static org.junit.Assert.*;

/** AntiAim's fallback rotation must not decide where a thrown pearl lands. */
public class PearlUseRotationTest {
    @Test public void antiAimFallbackReportsTheCameraBeforeAThrow() throws Exception {
        try (ProjectileFixture f = new ProjectileFixture()) {
            MoveFixModule fix = new MoveFixModule();
            f.base.modules.registerDynamic(fix);
            Queue queue = PathTestFixture.allocate(Queue.class);
            PathTestFixture.set(Queue.class, queue, "packets", new ArrayList<Packet<?>>());
            PathTestFixture.set(EntityPlayerSP.class, f.self, "sendQueue", queue);
            f.self.rotationYaw = 17.5F;
            f.self.rotationPitch = 23.5F;
            fix.setFallbackRotation("antiaim", 123.0F, 0.0F);
            // The walking packet has just carried the fallback rotation and the camera is back.
            fix.beginPacketRotation(f.self);
            fix.endPacketRotation(f.self);
            assertTrue(fix.usesFallbackRotation());
            assertEquals(17.5F, f.self.rotationYaw, 0.001F);

            MoveFixModule.reportCameraBeforeUse(f.self, new ItemStack(Items.ender_pearl));
            assertEquals(1, queue.packets.size());
            C03PacketPlayer look = (C03PacketPlayer) queue.packets.get(0);
            assertTrue(look.getRotating());
            assertEquals(17.5F, look.getYaw(), 0.001F);
            assertEquals(23.5F, look.getPitch(), 0.001F);

            // Items that do not fly along the rotation keep the anti-aim rotation private.
            queue.packets.clear();
            MoveFixModule.reportCameraBeforeUse(f.self, new ItemStack(Items.potionitem));
            assertTrue(queue.packets.isEmpty());

            // A real aiming producer keeps ownership of the use action.
            fix.setFakeRotation("killaura", 90.0F, 0.0F);
            assertFalse(fix.usesFallbackRotation());
            MoveFixModule.reportCameraBeforeUse(f.self, new ItemStack(Items.ender_pearl));
            assertTrue(queue.packets.isEmpty());
        }
    }

    public static class Queue extends NetHandlerPlayClient {
        List<Packet<?>> packets;
        protected Queue() { super(null, null, null, null); }
        @Override public void addToSendQueue(Packet packet) { packets.add(packet); }
    }
}
