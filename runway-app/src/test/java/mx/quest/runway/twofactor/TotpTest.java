package mx.quest.runway.twofactor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Codes against the RFC's own vectors, what is accepted and what is not, recovery codes, and the QR code read back. */
class TotpTest {

    /** RFC 6238 appendix B: the ASCII secret "12345678901234567890". */
    private static final String RFC = Base32.encode("12345678901234567890".getBytes(StandardCharsets.US_ASCII));

    @ParameterizedTest
    @CsvSource({"59,287082", "1111111109,081804", "1111111111,050471", "1234567890,005924", "2000000000,279037",
            "20000000000,353130"})
    void theCodesAreTheOnesOfRfc6238(long seconds, String code) {
        assertThat(Totp.code(RFC, Totp.stepAt(seconds * 1000))).isEqualTo(code);
    }

    @Test
    void base32IsTheOneOfRfc4648AndComesBack() {
        assertThat(Base32.encode("foobar".getBytes(StandardCharsets.US_ASCII))).isEqualTo("MZXW6YTBOI");
        assertThat(Base32.encode("fooba".getBytes(StandardCharsets.US_ASCII))).isEqualTo("MZXW6YTB");
        for (int length = 0; length < 24; length++) {
            byte[] bytes = new byte[length];
            Arrays.fill(bytes, (byte) 0xA7);
            assertThat(Base32.decode(Base32.encode(bytes))).isEqualTo(bytes);
        }
        assertThatThrownBy(() -> Base32.decode("SECRET1")).hasMessageNotContaining("SECRET1");
    }

    @Test
    void oneStepEitherWayIsAcceptedAndNoMore() {
        long now = 1_800_000_000_000L;
        long step = Totp.stepAt(now);
        for (long off = -3; off <= 3; off++) {
            OptionalLong accepted = Totp.accept(RFC, Totp.code(RFC, step + off), now, Long.MIN_VALUE);
            assertThat(accepted.isPresent()).as("offset %d", off).isEqualTo(Math.abs(off) <= 1);
        }
    }

    @Test
    void aCodeWorksOnceAndSoDoesEveryEarlierOne() {
        long now = 1_800_000_000_000L;
        long step = Totp.stepAt(now);
        assertThat(Totp.accept(RFC, Totp.code(RFC, step), now, step)).isEmpty();
        assertThat(Totp.accept(RFC, Totp.code(RFC, step - 1), now, step)).isEmpty();
        assertThat(Totp.accept(RFC, Totp.code(RFC, step + 1), now, step)).hasValue(step + 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "12345", "1234567", "12345a", "-12345", "１２３４５６", "123456,"})
    void anythingButSixAsciiDigitsIsNotACode(String typed) {
        assertThat(Totp.digits(typed)).isNull();
    }

    @Test
    void theTwoGroupsAnAppShowsAreOneCode() {
        assertThat(Totp.digits(" 123 456 ")).isEqualTo("123456");
        assertThat(Totp.digits(null)).isNull();
    }

    @Test
    void recoveryCodesAreDistinctAndForgiveHowTheyAreTyped() {
        var codes = RecoveryCodes.generate();
        assertThat(codes).hasSize(10).allMatch(c -> c.matches("[A-Z2-7]{4}(-[A-Z2-7]{4}){3}"));
        assertThat(new HashSet<>(codes)).hasSize(10);
        String code = codes.get(0);
        assertThat(RecoveryCodes.hash(" " + code.toLowerCase().replace("-", " ") + " ")).isEqualTo(RecoveryCodes.hash(code));
        assertThat(RecoveryCodes.hash("O1".repeat(8))).isEqualTo(RecoveryCodes.hash("0I".repeat(8)));
        assertThat(RecoveryCodes.hash("123456")).isNull();
        assertThat(RecoveryCodes.hash(null)).isNull();
    }

    @Test
    void theQrCodeReadsBackAsTheSetupText() throws Exception {
        String uri = Totp.setupUri("Café & Co: México", "ana@example.com", RFC);
        assertThat(uri).startsWith("otpauth://totp/Caf%C3%A9%20%26%20Co%20%20M%C3%A9xico:ana%40example.com?secret=" + RFC);
        String svg = QrSvg.draw(uri);
        assertThat(svg).doesNotContain("style=", "<script", "http://" + "x");
        assertThat(read(svg)).isEqualTo(uri);
    }

    /** Paints the SVG's runs into pixels and reads them with a decoder, as a phone would. */
    private static String read(String svg) throws Exception {
        Matcher box = Pattern.compile("viewBox=\"0 0 (\\d+) ").matcher(svg);
        assertThat(box.find()).isTrue();
        int size = Integer.parseInt(box.group(1));
        int scale = 4;
        int width = size * scale;
        int[] pixels = new int[width * width];
        Arrays.fill(pixels, 0xffffff);
        Matcher run = Pattern.compile("M(\\d+) (\\d+)h(\\d+)v1h-\\d+z").matcher(svg);
        while (run.find()) {
            int x = Integer.parseInt(run.group(1)) * scale;
            int y = Integer.parseInt(run.group(2)) * scale;
            int length = Integer.parseInt(run.group(3)) * scale;
            for (int row = y; row < y + scale; row++) {
                Arrays.fill(pixels, row * width + x, row * width + x + length, 0);
            }
        }
        return new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(
                new RGBLuminanceSource(width, width, pixels)))).getText();
    }
}
