// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The content rules that the fixtures state in Unicode code points, so a cut never splits a
 * character that takes two UTF-16 units, and the compact JSON that every language writes alike.
 */
class ContentTest {

    @Test
    void aLimitCountsCodePointsNotUtf16Units() {
        String text = "😀".repeat(5);
        assertEquals(10, text.length());
        assertEquals(5, Content.charCount(text));
        assertEquals("😀".repeat(3) + "... [cut from 5 chars]", Content.cut(text, 3));
    }

    @Test
    void aStringWithinTheLimitStaysAsItIs() {
        assertEquals("abc", Content.cut("abc", 3));
    }

    @Test
    void aKeptKeyWinsOverTheCredentialSuffixList() {
        Content.Redactor redactor = new Content.Redactor(List.of(), List.of("page_token"));
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("page_token", "p1");
        value.put("api_token", "t");
        assertEquals(Map.of("page_token", "p1", "api_token", "[REDACTED]"), redactor.redact(value));
    }

    @Test
    void aBearerValueIsRedactedWhereverItSits() {
        assertEquals(List.of("[REDACTED]", "plain"), new Content.Redactor().redact(List.of("Bearer abc.def", "plain")));
    }

    @Test
    void binaryContentIsOmittedWithItsLength() {
        Map<String, Object> image = Map.of("type", "image", "data", "QUJD", "mimeType", "image/png");
        assertEquals(
                Map.of("type", "image", "data", "[4 chars omitted]", "mimeType", "image/png"),
                new Content.Redactor().redact(image));
    }

    @Test
    void serializationIsCompact() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("a", List.of(1L, "x"));
        value.put("b", null);
        assertEquals("{\"a\":[1,\"x\"],\"b\":null}", Json.dumps(value));
    }

    @Test
    void serializationKeepsNonAsciiAndEscapesControlCharacters() {
        assertEquals("\"é\\n\\u0001\\\"\"", Json.dumps("é\n\u0001\""));
    }

    @Test
    void theSizeCountsUtf8Bytes() {
        // Two quotes, two bytes for é, four for the emoji.
        assertEquals(8, Json.byteSize("é😀"));
    }

    @Test
    void parsingKeepsKeyOrderAndNumberKinds() {
        Object parsed = Json.parse(" {\"b\": 1, \"a\": [2.5, true, null, \"\\u00e9\"]} ");
        assertEquals("{\"b\":1,\"a\":[2.5,true,null,\"é\"]}", Json.dumps(parsed));
        assertEquals(1L, ((Map<?, ?>) parsed).get("b"));
    }

    @Test
    void parsingRefusesTextThatIsNotJson() {
        assertThrows(IllegalArgumentException.class, () -> Json.parse("{\"a\":"));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("not json"));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("{} extra"));
    }
}
