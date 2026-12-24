<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use OpenTelemetry\API\Globals;
use OpenTelemetry\API\Metrics\MeterProviderInterface;
use OpenTelemetry\API\Trace\TracerProviderInterface;
use OpenTelemetry\Context\Propagation\TextMapPropagatorInterface;

/**
 * Where the core gets its tracer, meter and propagator.
 *
 * By default the core reads the global providers of the OpenTelemetry API
 * at the first message, not when it is built: a host often builds its MCP
 * server before it sets its SDK. The SDK never creates a provider of its own.
 */
final class CoreOptions
{
    private function __construct(
        private readonly ?TracerProviderInterface $tracerProvider,
        private readonly ?MeterProviderInterface $meterProvider,
        private readonly ?TextMapPropagatorInterface $propagator,
    ) {
    }

    /** The global providers and propagator, read at the first message. */
    public static function global(): self
    {
        return new self(null, null, null);
    }

    /** These providers and this propagator; a null one is read from the globals. */
    public static function of(
        ?TracerProviderInterface $tracerProvider = null,
        ?MeterProviderInterface $meterProvider = null,
        ?TextMapPropagatorInterface $propagator = null,
    ): self {
        return new self($tracerProvider, $meterProvider, $propagator);
    }

    public function tracerProvider(): TracerProviderInterface
    {
        return $this->tracerProvider ?? Globals::tracerProvider();
    }

    public function meterProvider(): MeterProviderInterface
    {
        return $this->meterProvider ?? Globals::meterProvider();
    }

    public function propagator(): TextMapPropagatorInterface
    {
        return $this->propagator ?? Globals::propagator();
    }
}
