package mx.quest.runway.ops.content;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import mx.quest.runway.icon.IconGenerationService;
import mx.quest.runway.icon.IconRasterizer;
import mx.quest.runway.icon.SiteIcon;
import mx.quest.runway.icon.SiteIconService;
import mx.quest.runway.icon.SiteManifestService;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.storage.IncomingFile;
import mx.quest.runway.storage.SiteFileStore;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Drawing every icon from one image, where the drawn icons do not all fit the limit. */
class IconOperationsTest {

    /** A gradient under many shapes: a small text, and a large image once it is 512 pixels wide. */
    private static byte[] detailed() {
        StringBuilder svg = new StringBuilder("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 64 64\">");
        for (int i = 0; i < 40; i++) {
            svg.append("<circle cx=\"").append(i * 13 % 64).append("\" cy=\"").append(i * 29 % 64).append("\" r=\"")
                    .append(3 + i % 9).append("\" fill=\"#").append(String.format("%06x", i * 402_653 & 0xffffff))
                    .append("\" fill-opacity=\"0.6\"/>");
        }
        return svg.append("</svg>").toString().getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void anIconDrawnTooLargeIsRefusedBeforeAnyIsReplaced(@TempDir Path external) throws Exception {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        SiteFileStore files = new SiteFileStore(StorageLayout.from(props));
        IconRasterizer rasterizer = new IconRasterizer();
        byte[] svg = detailed();
        long largest = rasterizer.toPng(svg, 512).length;
        assertThat(largest).as("the image is a case of it").isGreaterThan(svg.length);
        SiteIconService icons = new SiteIconService(files, event -> { }, largest - 1);
        SiteLogService siteLog = mock(SiteLogService.class);
        IconOperations operations = new IconOperations(mock(OperationGuard.class), icons,
                new IconGenerationService(rasterizer, icons), mock(SiteManifestService.class), siteLog);
        for (Mode mode : Mode.values()) {
            assertThatThrownBy(() -> operations.generate(mock(Caller.Token.class), "acme", IncomingFile.of(svg), mode))
                    .isInstanceOfSatisfying(OperationException.class, refused -> {
                        assertThat(refused.code()).isEqualTo("icon.too-large");
                        assertThat(refused.getMessage()).contains("icon-512");
                    });
        }
        for (SiteIcon icon : SiteIcon.values()) {
            assertThat(icons.present("acme", icon)).as(icon.key()).isFalse();
        }
        verifyNoInteractions(siteLog);
    }
}
