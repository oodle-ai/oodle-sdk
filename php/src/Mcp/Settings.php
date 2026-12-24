<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

/** The options after resolution: no unset option and no shorthand. */
final class Settings
{
    /** @var array<string, true> */
    public readonly array $metricAttributeSet;

    /**
     * @param list<string>                            $redactKeys
     * @param list<string>                            $keepKeys
     * @param array<string, mixed>                    $attributes
     * @param (\Closure(ProviderRequest): mixed)|null $attributesProvider
     * @param list<string>                            $baggageAttributes
     * @param list<string>                            $metricAttributes
     */
    public function __construct(
        public readonly bool $captureContent,
        public readonly int $maxContentChars,
        public readonly array $redactKeys,
        public readonly array $keepKeys,
        public readonly bool $traceNotifications,
        public readonly bool $augmentInstructions,
        public readonly IntentSettings $intent,
        public readonly FeedbackSettings $feedback,
        public readonly array $attributes,
        public readonly ?\Closure $attributesProvider,
        public readonly array $baggageAttributes,
        public readonly array $metricAttributes,
        public readonly bool $captureToolDefinitions = true,
    ) {
        $this->metricAttributeSet = array_fill_keys($metricAttributes, true);
    }
}
