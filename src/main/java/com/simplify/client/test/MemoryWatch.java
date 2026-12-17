package com.simplify.client.test;

import com.simplify.Simplify;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.util.List;

/**
 * Test-only diagnostic: logs Java heap and direct-buffer use whenever either jumps, every frame, so a sudden
 * out-of-memory (which Minecraft swallows, and which can leave no room to log at the moment it happens) shows its
 * build-up in the log first.
 */
final class MemoryWatch {

    private static final long HEAP_STEP = 256L << 20, DIRECT_STEP = 64L << 20;
    private final Runtime rt = Runtime.getRuntime();
    private BufferPoolMXBean direct;
    private long lastHeap, lastDirect, frames;

    MemoryWatch() {
        List<BufferPoolMXBean> pools = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class);
        for (BufferPoolMXBean p : pools) {
            if ("direct".equals(p.getName())) {
                direct = p;
            }
        }
    }

    @SubscribeEvent
    public void onRenderTick(TickEvent.RenderTickEvent e) {
        if (e.phase != TickEvent.Phase.START) {
            return;
        }
        frames++;
        long heap = rt.totalMemory() - rt.freeMemory();
        long dir = direct != null ? direct.getMemoryUsed() : 0;
        boolean jump = Math.abs(heap - lastHeap) > HEAP_STEP || Math.abs(dir - lastDirect) > DIRECT_STEP;
        if (jump || frames % 2000 == 0) {
            Simplify.LOG.info("[MemoryWatch] frame {}: heap {} MB used (committed {} of max {} MB), direct buffers {} MB in {}{}",
                    frames, heap >> 20, rt.totalMemory() >> 20, rt.maxMemory() >> 20, dir >> 20,
                    direct != null ? direct.getCount() : -1, jump ? "  <-- jump" : "");
            lastHeap = heap;
            lastDirect = dir;
        }
    }
}
