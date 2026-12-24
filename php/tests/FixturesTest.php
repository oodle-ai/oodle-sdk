<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Tests;

use Oodle\Sdk\Tests\Support\Harness;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;

/** Every golden fixture in `spec/fixtures` passes through the core. */
final class FixturesTest extends TestCase
{
    /**
     * @return iterable<string, array{string}>
     */
    public static function fixtures(): iterable
    {
        foreach (Harness::fixturePaths() as $path) {
            yield basename($path, '.json') => [$path];
        }
    }

    public function testTheSpecHasFixtures(): void
    {
        self::assertGreaterThan(50, \count(Harness::fixturePaths()));
    }

    #[DataProvider('fixtures')]
    public function testFixture(string $path): void
    {
        Harness::run(Harness::readFixture($path))->check();
        $this->addToAssertionCount(1);
    }
}
