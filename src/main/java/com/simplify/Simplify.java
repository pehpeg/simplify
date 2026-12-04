package com.simplify;

import com.simplify.client.SimplifyClient;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.relauncher.Side;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

@Mod(
        modid = Simplify.MODID,
        name = Simplify.NAME,
        version = Tags.VERSION,
        clientSideOnly = true,
        acceptableRemoteVersions = "*",
        dependencies = "required-after:mixinbooter;after:vintagium",
        guiFactory = "com.simplify.client.gui.SimplifyGuiFactory"
)
public class Simplify {
    public static final String MODID = "simplify";
    public static final String NAME = "Simplify";
    public static final Logger LOG = LogManager.getLogger(NAME);

    /** Relictium registers itself under the mod id "vintagium". */
    public static boolean relictiumPresent;

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        relictiumPresent = Loader.isModLoaded("vintagium");
        LOG.info("Simplify starting. Relictium detected: {}", relictiumPresent);
        if (FMLCommonHandler.instance().getSide() == Side.CLIENT) {
            SimplifyClient.init();
        }
    }
}
