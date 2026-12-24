<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Tests\Unit;

use Oodle\Sdk\Semconv;
use Oodle\Sdk\Tests\Support\Harness;
use PHPUnit\Framework\TestCase;

/** The constants class and the spec name the same proposed names. */
final class SemconvTest extends TestCase
{
    /**
     * @return list<string>
     */
    private static function proposedInSpec(): array
    {
        $text = (string) file_get_contents(Harness::specDir().'/mcp/attributes.md');
        $section = explode('### Hosts with names of their own', explode('## 11. Proposed names', $text, 2)[1], 2)[0];
        preg_match_all('/^\| `([a-z_.]+)` \|/m', $section, $matches);
        $names = $matches[1];
        sort($names);

        return $names;
    }

    public function testTheProposedNamesEqualTheSpecTable(): void
    {
        $proposed = Semconv::PROPOSED;
        sort($proposed);

        self::assertSame(self::proposedInSpec(), $proposed);
    }

    public function testNoConstantCarriesAVendorPrefix(): void
    {
        $values = [];
        foreach ((new \ReflectionClass(Semconv::class))->getConstants() as $value) {
            if (\is_string($value)) {
                $values[] = $value;
            }
        }

        self::assertNotSame([], $values);
        self::assertSame([], array_values(array_filter($values, static fn (string $v): bool => str_starts_with($v, 'oodle.'))));
    }

    public function testEveryProposedNameIsAnSdkAttributeOrASignal(): void
    {
        foreach (Semconv::PROPOSED as $name) {
            if (!\in_array($name, Semconv::PROPOSED_SIGNALS, true)) {
                self::assertContains($name, Semconv::SDK_SPAN_ATTRIBUTES, $name);
            }
        }
    }
}
