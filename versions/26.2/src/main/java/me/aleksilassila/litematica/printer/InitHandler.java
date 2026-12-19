package me.aleksilassila.litematica.printer;

import fi.dy.masa.litematica.render.infohud.InfoHud;
import fi.dy.masa.malilib.event.WorldLoadHandler;
import fi.dy.masa.malilib.interfaces.IInitializationHandler;
import fi.dy.masa.malilib.interfaces.IWorldLoadListener;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.config.HotkeysCallback;
import fi.dy.masa.malilib.event.RenderEventHandler;
import me.aleksilassila.litematica.printer.render.BlockHighlightRenderer;
import me.aleksilassila.litematica.printer.render.MissingMaterialHudRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;

public class InitHandler implements IInitializationHandler {
    @Override
    public void registerModHandlers() {
        Configs.init();
        HotkeysCallback.initCallbacks();
        MissingMaterialHudRenderer.INSTANCE.register(true);

        // Litematica drops every info HUD renderer whenever a world is left. Without
        // re-registering, the material table would disappear after the first logout
        // and only come back after a game restart.
        WorldLoadHandler.getInstance().registerWorldLoadPostHandler(new IWorldLoadListener() {
            @Override
            public void onWorldLoadPost(ClientLevel worldJoin, ClientLevel worldLeave, Minecraft mc) {
                if (worldJoin != null) {
                    MissingMaterialHudRenderer.INSTANCE.register(InfoHud.getInstance().isEnabled());
                }
            }
        });

        RenderEventHandler.getInstance().registerWorldLastRenderer(new BlockHighlightRenderer());
    }
}
