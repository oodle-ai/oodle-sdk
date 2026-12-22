<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use Oodle\Sdk\Core\Json;
use Oodle\Sdk\Core\Logging;
use Oodle\Sdk\Semconv;
use OpenTelemetry\API\Baggage\Baggage;
use OpenTelemetry\Context\ContextInterface;

/**
 * Domain attributes: values the host application adds to the SDK's data.
 *
 * The SDK names none of them. The rules are in `spec/mcp/attributes.md`,
 * section 9: a provider never fails the call, a value must be an attribute
 * type, and a domain key never replaces a name the SDK sets.
 *
 * @internal
 */
final class DomainAttributes
{
    /**
     * A provider failure repeats on every message. One line per minute tells
     * the operator, and more would hide the rest of the log.
     */
    public const PROVIDER_WARNING_INTERVAL_S = 60.0;

    /** @var (\Closure(): float)|null the clock the warning interval runs on, in seconds; a test replaces it */
    public static ?\Closure $clock = null;

    /** @var array<string, true> */
    private static array $sdkKeys = [];

    /** @var array<string, true> */
    private array $ignoredKeysWarned = [];

    // null means "never warned". A zero start would hide the first warning on
    // a host whose clock is still inside the interval.
    private ?float $lastProviderWarning = null;

    /** @var array<string, mixed> */
    private readonly array $staticValues;

    public function __construct(private readonly Settings $settings)
    {
        if ([] === self::$sdkKeys) {
            self::$sdkKeys = array_fill_keys(Semconv::SDK_SPAN_ATTRIBUTES, true);
        }
        $this->staticValues = $this->clean($settings->attributes, 'attributes');
    }

    /**
     * The domain attributes of one message, in precedence order.
     *
     * @return array<string, mixed>
     */
    public function forMessage(?ProviderRequest $request, ContextInterface $context): array
    {
        $values = $this->staticValues;
        if ([] !== $this->settings->baggageAttributes) {
            $baggage = Baggage::fromContext($context);
            foreach ($this->settings->baggageAttributes as $key) {
                $item = $baggage->getValue($key);
                if (null !== $item) {
                    $values[$key] = \is_scalar($item) ? (string) $item : Json::dumps($item);
                }
            }
        }
        $provider = $this->settings->attributesProvider;
        if (null !== $provider && null !== $request) {
            foreach ($this->fromProvider($provider, $request) as $key => $value) {
                $values[$key] = $value;
            }
        }

        return $values;
    }

    /** Whether the host asked for a provider, so a hook knows to build its request. */
    public function hasProvider(): bool
    {
        return null !== $this->settings->attributesProvider;
    }

    /**
     * Only the keys the host allowed on metrics: each value is a series.
     *
     * @param array<string, mixed> $values
     *
     * @return array<string, mixed>
     */
    public function forMetrics(array $values): array
    {
        $out = [];
        foreach ($values as $key => $value) {
            if (isset($this->settings->metricAttributeSet[$key])) {
                $out[$key] = $value;
            }
        }

        return $out;
    }

    /**
     * @param \Closure(ProviderRequest): mixed $provider
     *
     * @return array<string, mixed>
     */
    private function fromProvider(\Closure $provider, ProviderRequest $request): array
    {
        try {
            $result = $provider($request);
        } catch (\Throwable $e) {
            $this->warnProvider('attributes_provider failed: '.Logging::describe($e));

            return [];
        }
        if (!\is_array($result) || ([] !== $result && array_is_list($result))) {
            $this->warnProvider('attributes_provider failed: returned '.Json::typeName($result).', not a mapping');

            return [];
        }

        return $this->clean($result, 'attributes_provider');
    }

    /**
     * @param array<array-key, mixed> $values
     *
     * @return array<string, mixed>
     */
    private function clean(array $values, string $source): array
    {
        $out = [];
        foreach ($values as $key => $value) {
            $key = (string) $key;
            if (isset(self::$sdkKeys[$key])) {
                $this->warnIgnored($key);
                continue;
            }
            if (!Attrs::isAttributeValue($value)) {
                $this->warnProvider($source.": value of '".$key."' is not an attribute type (".Json::typeName($value).'); dropped');
                continue;
            }
            $out[$key] = $value;
        }

        return $out;
    }

    private function warnIgnored(string $key): void
    {
        if (!isset($this->ignoredKeysWarned[$key])) {
            $this->ignoredKeysWarned[$key] = true;
            Logging::warn(Logging::MCP_LOGGER, 'domain attribute ignored: '.$key.' is set by the SDK');
        }
    }

    private function warnProvider(string $text): void
    {
        $clock = self::$clock;
        $now = null === $clock ? hrtime(true) / 1e9 : $clock();
        if (null !== $this->lastProviderWarning && $now - $this->lastProviderWarning < self::PROVIDER_WARNING_INTERVAL_S) {
            return;
        }
        $this->lastProviderWarning = $now;
        Logging::warn(Logging::MCP_LOGGER, $text);
    }
}
