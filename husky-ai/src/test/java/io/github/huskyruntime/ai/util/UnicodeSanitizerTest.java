package io.github.huskyruntime.ai.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class UnicodeSanitizerTest {

    @Test
    void fastPathReturnsExactReferenceForCleanStrings() {
        assertNull(UnicodeSanitizer.sanitizeSurrogates(null));

        String empty = "";
        assertSame(empty, UnicodeSanitizer.sanitizeSurrogates(empty));

        String ascii = "Hello, world! 12345";
        assertSame(ascii, UnicodeSanitizer.sanitizeSurrogates(ascii));

        String cjk = "你好世界，这是中文测试。";
        assertSame(cjk, UnicodeSanitizer.sanitizeSurrogates(cjk));

        String validEmoji = "Hello 🙈🚀🎉 World";
        assertSame(validEmoji, UnicodeSanitizer.sanitizeSurrogates(validEmoji));
    }

    @Test
    void removesUnpairedAndReversedSurrogatesWhilePreservingValidContent() {
        char high = '\uD83D';
        char low = '\uDE48'; // 🙈 is \uD83D\uDE48

        assertEquals("Text  here", UnicodeSanitizer.sanitizeSurrogates("Text " + high + " here"));
        assertEquals("Text  here", UnicodeSanitizer.sanitizeSurrogates("Text " + low + " here"));
        assertEquals("ab", UnicodeSanitizer.sanitizeSurrogates("a" + low + high + "b"));
        assertEquals("prefix", UnicodeSanitizer.sanitizeSurrogates("prefix" + high));
        assertEquals("suffix", UnicodeSanitizer.sanitizeSurrogates(low + "suffix"));

        // Simulate substring truncation cutting an emoji in half
        String emojiMsg = "Hi 🙈";
        String truncated = emojiMsg.substring(0, emojiMsg.length() - 1);
        assertEquals("Hi ", UnicodeSanitizer.sanitizeSurrogates(truncated));

        // Mixed valid emoji + unpaired surrogate
        assertEquals("ok 🙈 done", UnicodeSanitizer.sanitizeSurrogates("ok 🙈" + high + " done"));
    }
}
