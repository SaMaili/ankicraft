package dev.ankicraft.client.mixin;

import java.awt.Font;
import java.awt.Graphics2D;
import org.scilab.forge.jlatexmath.CharBox;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(value = CharBox.class, remap = false)
class CharBoxMixin {
    @Redirect(method = "draw", at = @At(value = "INVOKE", target = "Ljava/awt/Graphics2D;drawChars([CIIII)V"))
    private void ankicraft$drawGlyph(Graphics2D graphics, char[] chars, int offset, int length, int x, int y) {
        if (length == 1 && chars[offset] == '\u00ad') {
            Font font = graphics.getFont();
            // JLaTeXMath 1.0.7 uses this slot for math symbols. Java hides the soft
            // hyphen during character mapping, so draw the original font glyph by ID.
            int glyphId = switch (font.getPSName()) {
                case "jlm_msbm10" -> 105;
                case "jlm_cmbxti10", "jlm_cmex10", "jlm_cmmi10", "jlm_cmr10",
                     "jlm_cmssbx10", "jlm_cmsy10", "jlm_cmti10", "jlm_cmtt10" -> 109;
                case "jlm_cmbsy10", "jlm_cmbx10", "jlm_cmmib10", "jlm_cmss10",
                     "jlm_cmssi10", "jlm_msam10" -> 110;
                default -> -1;
            };
            if (glyphId >= 0) {
                graphics.drawGlyphVector(font.createGlyphVector(graphics.getFontRenderContext(), new int[]{glyphId}), x, y);
                return;
            }
        }
        graphics.drawChars(chars, offset, length, x, y);
    }
}
