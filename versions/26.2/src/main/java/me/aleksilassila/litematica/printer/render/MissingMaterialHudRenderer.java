package me.aleksilassila.litematica.printer.render;

import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.locale.Language;
import net.minecraft.world.item.ItemStack;
import fi.dy.masa.litematica.render.infohud.IInfoHudRenderer;
import fi.dy.masa.litematica.render.infohud.InfoHud;
import fi.dy.masa.litematica.render.infohud.RenderPhase;
import fi.dy.masa.malilib.config.HudAlignment;
import fi.dy.masa.malilib.util.GuiUtils;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.printer.MissingMaterialTracker;
import me.aleksilassila.litematica.printer.printer.MissingMaterialTracker.Row;

/**
 * Material table overlay: what the in-range schematic still needs, split into the
 * materials the player carries and the ones that are missing. The data comes
 * straight from the search rounds, so it is complete and updates every round
 * instead of following whatever job the consumer happens to be chewing on.
 */
public class MissingMaterialHudRenderer implements IInfoHudRenderer
{
    public static final MissingMaterialHudRenderer INSTANCE = new MissingMaterialHudRenderer();

    /** Frames and rows this renderer has drawn since the game started (diagnostics). */
    private volatile int renderedFrames;
    private volatile int renderedRows;

    private static final String KEY_MISSING_TITLE = "litematica-printer.hud.missing.title";
    private static final String KEY_AVAILABLE_TITLE = "litematica-printer.hud.material.available.title";
    private static final String KEY_OVERFLOW = "litematica-printer.hud.missing.overflow";

    private static final int LINE_HEIGHT = 16;
    private static final int MAX_ROWS_PER_SECTION = 10;
    private static final int BG_COLOR = 0xA0000000;
    private static final int TEXT_COLOR = 0xFFFFFFFF;
    private static final int TEXT_COLOR_GRAY = 0xFF808080;
    private static final int BG_MARGIN = 2;
    private static final int ICON_TEXT_OFFSET = 18;

    @Override
    public boolean getShouldRenderText(RenderPhase phase)
    {
        return false;
    }

    /**
     * Adds the material table to Litematica's info HUD. {@code enabled} only takes
     * effect when the renderer is newly added; an already registered renderer is left
     * alone, so the player's info HUD toggle is not overridden on world changes.
     */
    public void register(boolean enabled)
    {
        InfoHud.getInstance().addInfoHudRenderer(this, enabled);
    }

    public int getRenderedFrames()
    {
        return renderedFrames;
    }

    public int getRenderedRows()
    {
        return renderedRows;
    }

    @Override
    public boolean getShouldRenderCustom()
    {
        if (!Configs.Core.MISSING_MATERIAL_HUD.getBooleanValue()) return false;
        MissingMaterialTracker tracker = MissingMaterialTracker.getInstance();
        return tracker.hasMissing() || tracker.hasAvailable();
    }

    @Override
    public boolean shouldRenderInGuis()
    {
        return true;
    }

    @Override
    public List<String> getText(RenderPhase phase)
    {
        return List.of();
    }

    public int render(GuiGraphicsExtractor drawContext, int xOffset, int yOffset, HudAlignment alignment)
    {
        MissingMaterialTracker tracker = MissingMaterialTracker.getInstance();
        List<Row> missing = tracker.getMissing();
        List<Row> available = tracker.getAvailable();
        if (missing.isEmpty() && available.isEmpty()) return 0;
        renderedFrames++;
        renderedRows = missing.size() + available.size();

        Minecraft mc = Minecraft.getInstance();
        Font font = mc.font;

        String missingTitle = text(KEY_MISSING_TITLE, missing.size());
        String availableTitle = text(KEY_AVAILABLE_TITLE, available.size());

        Section missingSection = new Section(missingTitle, missing);
        Section availableSection = new Section(availableTitle, available);
        int lineCount = missingSection.lineCount() + availableSection.lineCount();
        int contentHeight = lineCount * LINE_HEIGHT;

        int maxTextLength = 0;
        maxTextLength = Math.max(maxTextLength, missingSection.maxTextWidth(font));
        maxTextLength = Math.max(maxTextLength, availableSection.maxTextWidth(font));
        final int maxLineLength = maxTextLength + 20;

        int posX = xOffset + BG_MARGIN;
        switch (alignment)
        {
            case TOP_RIGHT:
            case BOTTOM_RIGHT:
                posX = GuiUtils.getScaledWindowWidth() - maxLineLength - xOffset - BG_MARGIN;
                break;
            case CENTER:
                posX = (int) (GuiUtils.getScaledWindowWidth() / 2.0 - maxLineLength / 2.0 - xOffset);
                break;
            default:
                break;
        }

        int posY = yOffset + BG_MARGIN;
        {
            int scaledHeight = GuiUtils.getScaledWindowHeight();
            if (alignment == HudAlignment.BOTTOM_RIGHT || alignment == HudAlignment.BOTTOM_LEFT) {
                posY = scaledHeight - posY - contentHeight;
            } else if (alignment == HudAlignment.CENTER) {
                posY = (int) (scaledHeight / 2.0 - contentHeight / 2.0 + posY);
            }
        }

        int x1 = posX - BG_MARGIN;
        int y1 = posY - BG_MARGIN;
        int x2 = x1 + maxLineLength + BG_MARGIN * 2;
        int y2 = y1 + contentHeight + BG_MARGIN;

        drawContext.fill(x1, y1, x2, y2, BG_COLOR);

        int lineY = posY;
        lineY = missingSection.draw(drawContext, font, posX, lineY);
        lineY = availableSection.draw(drawContext, font, posX, lineY);

        return contentHeight + 4;
    }

    private static String text(String key, int count)
    {
        return String.format(Language.getInstance().getOrDefault(key), count);
    }

    /** A title line plus up to {@link #MAX_ROWS_PER_SECTION} material rows. */
    private record Section(String title, List<Row> rows)
    {
        private int shownCount()
        {
            return Math.min(rows.size(), MAX_ROWS_PER_SECTION);
        }

        private boolean hasOverflow()
        {
            return rows.size() > MAX_ROWS_PER_SECTION;
        }

        int lineCount()
        {
            if (rows.isEmpty()) return 0;
            return 1 + shownCount() + (hasOverflow() ? 1 : 0);
        }

        int maxTextWidth(Font font)
        {
            if (rows.isEmpty()) return 0;
            int width = font.width(strip(title));
            if (hasOverflow()) {
                width = Math.max(width, font.width(overflowText(rows.size() - MAX_ROWS_PER_SECTION)));
            }
            for (int i = 0; i < shownCount(); i++) {
                width = Math.max(width, font.width(strip(label(rows.get(i)))) + ICON_TEXT_OFFSET);
            }
            return width;
        }

        int draw(GuiGraphicsExtractor drawContext, Font font, int posX, int lineY)
        {
            if (rows.isEmpty()) return lineY;
            drawContext.text(font, title, posX + 2, lineY + 2, TEXT_COLOR, true);
            lineY += LINE_HEIGHT;

            int itemY = lineY;
            for (int i = 0; i < shownCount(); i++) {
                Row row = rows.get(i);
                ItemStack stack = row.item.getDefaultInstance();
                drawContext.item(stack, posX, itemY);
                drawContext.text(font, label(row), posX + ICON_TEXT_OFFSET, itemY + 4,
                        TEXT_COLOR, true);
                itemY += LINE_HEIGHT;
            }
            if (hasOverflow()) {
                drawContext.text(font, overflowText(rows.size() - MAX_ROWS_PER_SECTION),
                        posX + 2, itemY + 4, TEXT_COLOR_GRAY, true);
                itemY += LINE_HEIGHT;
            }
            return itemY;
        }

        private static String label(Row row)
        {
            return row.name().getString() + " §8×" + row.count();
        }

        private static String overflowText(int hidden)
        {
            return String.format(Language.getInstance().getOrDefault(KEY_OVERFLOW), hidden);
        }

        private static String strip(String text)
        {
            return text.replaceAll("§[0-9a-fA-Fklmnor]", "");
        }
    }
}
