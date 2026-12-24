<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Tests\Unit;

use Oodle\Sdk\Core\Content;
use Oodle\Sdk\Core\Json;
use Oodle\Sdk\Core\Redactor;
use PHPUnit\Framework\TestCase;

/** Serialization, limits and redaction of captured content. */
final class ContentTest extends TestCase
{
    public function testAStringWithinTheLimitStaysAsItIs(): void
    {
        self::assertSame('abc', Content::cut('abc', 3));
        self::assertSame('ab... [cut from 3 chars]', Content::cut('abc', 2));
    }

    public function testTheLimitCountsCodePoints(): void
    {
        // Four code points, one of them outside the basic plane.
        $text = "a\u{e9}\u{1F600}b";

        self::assertSame(4, Content::charCount($text));
        self::assertSame("a\u{e9}\u{1F600}", Content::take($text, 3));
        self::assertSame("a\u{e9}... [cut from 4 chars]", Content::cut($text, 2));
    }

    public function testAKeptKeyWinsOverTheCredentialSuffixList(): void
    {
        $redactor = new Redactor(['session'], ['next_token']);
        $value = Json::parse('{"api_key":"k","nextToken":"n","page_token":"p","SessionID":"s","my-session":"m"}');

        self::assertSame(
            '{"api_key":"[REDACTED]","nextToken":"n","page_token":"[REDACTED]","SessionID":"s","my-session":"[REDACTED]"}',
            Json::dumps($redactor->redact($value)),
        );
    }

    public function testABearerValueIsRedactedWhereverItSits(): void
    {
        $value = Json::parse('{"headers":["Bearer abc.def","plain"],"note":"Basic dXNlcg=="}');

        self::assertSame('{"headers":["[REDACTED]","plain"],"note":"[REDACTED]"}', Json::dumps((new Redactor())->redact($value)));
    }

    public function testBinaryContentIsOmittedWithItsLength(): void
    {
        $value = Json::parse('[{"type":"image","data":"QUJD","mimeType":"image/png"},{"uri":"x","blob":"QUJDRA=="}]');

        self::assertSame(
            '[{"type":"image","data":"[4 chars omitted]","mimeType":"image/png"},{"uri":"x","blob":"[8 chars omitted]"}]',
            Json::dumps((new Redactor())->redact($value)),
        );
    }

    public function testSerializationIsCompactAndKeepsNonAscii(): void
    {
        $value = Json::parse('{"a": [1, 2.5, true, null], "b": "caf\u00e9 / \u2028", "c": {}, "d": []}');

        self::assertSame("{\"a\":[1,2.5,true,null],\"b\":\"caf\u{e9} / \u{2028}\",\"c\":{},\"d\":[]}", Json::dumps($value));
        self::assertSame('"\u0001\n"', Json::dumps("\x01\n"));
        self::assertSame(\strlen("{\"b\":\"caf\u{e9}\"}"), Json::byteSize(Json::parse('{"b":"café"}')));
    }

    public function testParsingKeepsKeyOrderAndRefusesTextThatIsNotJson(): void
    {
        self::assertSame('{"z":1,"a":2}', Json::dumps(Json::parse('{"z":1,"a":2}')));
        $this->expectException(\JsonException::class);
        Json::parse('{"a":');
    }
}
