<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use Oodle\Sdk\Semconv;
use Oodle\Sdk\Version;
use OpenTelemetry\API\Metrics\CounterInterface;
use OpenTelemetry\API\Metrics\HistogramInterface;
use OpenTelemetry\API\Metrics\MeterInterface;
use OpenTelemetry\API\Metrics\MeterProviderInterface;
use OpenTelemetry\API\Metrics\ObserverInterface;

/**
 * The instruments of the MCP module, created lazily on the given meter provider.
 *
 * @internal
 */
final class Instruments
{
    public const SCOPE_NAME = 'oodle_sdk.mcp';
    private const UNKNOWN_HOST = 'unknown';

    /**
     * How many client names a server keeps as metric values. A client chooses
     * its own name, so the names are not a known set; the first ones a process
     * sees are the coding agents that call it, and later names go to _OTHER so
     * a stream of made-up names cannot make a series for each.
     */
    public const MAX_CLIENT_NAMES = 20;

    private const COPIED_KEYS = [
        Semconv::GEN_AI_OPERATION_NAME,
        Semconv::ERROR_TYPE,
        Semconv::RPC_STATUS_CODE,
        Semconv::MCP_PROTOCOL_VERSION,
        Semconv::NETWORK_TRANSPORT,
        Semconv::NETWORK_PROTOCOL_NAME,
        Semconv::NETWORK_PROTOCOL_VERSION,
        Semconv::SERVER_ADDRESS,
        Semconv::SERVER_PORT,
    ];

    private readonly MeterInterface $meter;
    private ?string $host = null;

    /** @var array<string, HistogramInterface> */
    private array $histograms = [];
    private ?CounterInterface $feedbackReports = null;

    /** @var array<string, true>|null */
    private static ?array $knownMethods = null;

    public function __construct(private readonly MeterProviderInterface $provider)
    {
        $this->meter = $provider->getMeter(self::SCOPE_NAME, Version::VERSION);
    }

    private function histogram(string $name, string $unit, string $description): HistogramInterface
    {
        if (!isset($this->histograms[$name])) {
            $buckets = 'By' === $unit ? Semconv::SIZE_BUCKETS : Semconv::DURATION_BUCKETS;
            $this->histograms[$name] = $this->meter->createHistogram(
                $name,
                $unit,
                $description,
                ['ExplicitBucketBoundaries' => $buckets],
            );
        }

        return $this->histograms[$name];
    }

    /**
     * @param array<string, mixed> $attributes
     */
    public function recordServerDuration(float $seconds, array $attributes): void
    {
        $this->histogram(Semconv::METRIC_SERVER_OPERATION_DURATION, 's', 'MCP request or notification duration as observed on the receiver')
            ->record($seconds, $this->stamp($attributes));
    }

    /**
     * @param array<string, mixed> $attributes
     */
    public function recordClientDuration(float $seconds, array $attributes): void
    {
        $this->histogram(Semconv::METRIC_CLIENT_OPERATION_DURATION, 's', 'MCP request or notification duration as observed on the sender')
            ->record($seconds, $this->stamp($attributes));
    }

    /**
     * @param array<string, mixed> $attributes
     */
    public function recordServerSession(float $seconds, array $attributes): void
    {
        $this->histogram(Semconv::METRIC_SERVER_SESSION_DURATION, 's', 'The duration of the MCP session as observed on the MCP server')
            ->record($seconds, $this->stamp($attributes));
    }

    /**
     * @param array<string, mixed> $attributes
     */
    public function recordClientSession(float $seconds, array $attributes): void
    {
        $this->histogram(Semconv::METRIC_CLIENT_SESSION_DURATION, 's', 'The duration of the MCP session as observed on the MCP client')
            ->record($seconds, $this->stamp($attributes));
    }

    /**
     * @param array<string, mixed> $attributes
     */
    public function recordServerRequestSize(int $bytes, array $attributes): void
    {
        $this->histogram(Semconv::METRIC_SERVER_REQUEST_SIZE, 'By', 'Size of the MCP request messages as observed on the receiver')
            ->record($bytes, $this->stamp($attributes));
    }

    /**
     * @param array<string, mixed> $attributes
     */
    public function recordServerResponseSize(int $bytes, array $attributes): void
    {
        $this->histogram(Semconv::METRIC_SERVER_RESPONSE_SIZE, 'By', 'Size of the MCP reply messages as observed on the server')
            ->record($bytes, $this->stamp($attributes));
    }

    /**
     * @param array<string, mixed> $attributes
     */
    public function recordClientRequestSize(int $bytes, array $attributes): void
    {
        $this->histogram(Semconv::METRIC_CLIENT_REQUEST_SIZE, 'By', 'Size of the MCP request messages as observed on the sender')
            ->record($bytes, $this->stamp($attributes));
    }

    /**
     * @param array<string, mixed> $attributes
     */
    public function recordClientResponseSize(int $bytes, array $attributes): void
    {
        $this->histogram(Semconv::METRIC_CLIENT_RESPONSE_SIZE, 'By', 'Size of the MCP reply messages as observed on the client')
            ->record($bytes, $this->stamp($attributes));
    }

    /**
     * @param array<string, mixed> $attributes
     */
    public function addFeedbackReport(array $attributes): void
    {
        $this->feedbackReports ??= $this->meter->createCounter(
            Semconv::METRIC_GEN_AI_FEEDBACK_REPORTS,
            '{report}',
            'Feedback reports that agents sent',
        );
        $this->feedbackReports->add(1, $this->stamp($attributes));
    }

    /**
     * The catalogs on each meter provider, and the provider's gauges.
     *
     * One provider gets one set of gauges, whatever the number of server
     * cores in the process: two cores that each made the gauges would export
     * two points for one series. A provider that the host drops takes its
     * gauges with it.
     *
     * @var \WeakMap<MeterProviderInterface, \WeakMap<ToolCatalog, true>>|null
     */
    private static ?\WeakMap $catalogs = null;

    /** Report the sizes of the catalog on the tool-size gauges. */
    public function observeCatalog(ToolCatalog $catalog): void
    {
        self::$catalogs ??= new \WeakMap();
        $catalogs = self::$catalogs[$this->provider] ?? null;
        if (null === $catalogs) {
            /** @var \WeakMap<ToolCatalog, true> $catalogs */
            $catalogs = new \WeakMap();
            self::$catalogs[$this->provider] = $catalogs;
            $this->catalogGauge(Semconv::METRIC_SERVER_TOOL_DEFINITION_SIZE, 'Size of each tool definition in the MCP tools/list reply', 'definition', $catalogs);
            $this->catalogGauge(Semconv::METRIC_SERVER_TOOL_DESCRIPTION_SIZE, 'Size of the description of each tool in the MCP tools/list reply', 'description', $catalogs);
            $this->catalogGauge(Semconv::METRIC_SERVER_TOOL_INPUT_SCHEMA_SIZE, 'Size of the input schema of each tool in the MCP tools/list reply', 'inputSchema', $catalogs);
        }
        $catalogs[$catalog] = true;
    }

    /**
     * A point holds the largest size that a catalog has for the tool.
     *
     * @param 'definition'|'description'|'inputSchema' $pick
     * @param \WeakMap<ToolCatalog, true>              $catalogs
     */
    private function catalogGauge(string $name, string $description, string $pick, \WeakMap $catalogs): void
    {
        $this->meter->createObservableGauge($name, 'By', $description, [], function (ObserverInterface $observer) use ($pick, $catalogs): void {
            $largest = [];
            foreach ($catalogs as $catalog => $_) {
                foreach ($catalog->snapshot() as $tool => $sizes) {
                    $largest[$tool] = max($largest[$tool] ?? 0, $sizes[$pick]);
                }
            }
            foreach ($largest as $tool => $value) {
                $observer->observe($value, $this->stamp([Semconv::GEN_AI_TOOL_NAME => (string) $tool]));
            }
        });
    }

    /**
     * Adds service.instance.id to each point when the resource lacks it.
     *
     * Every replica of a service exports the same resource when nothing names
     * the process. Their cumulative series then have the same identity, and the
     * backend reads the counts of one replica after the other as resets. The id
     * keeps one series for each process (spec section 5, "Process identity").
     *
     * @param array<string, mixed> $attributes
     *
     * @return array<non-empty-string, bool|int|float|string|array<mixed>|null>
     */
    private function stamp(array $attributes): array
    {
        $host = $this->hostOrNone();
        if (null !== $host && !\array_key_exists(Semconv::SERVICE_INSTANCE_ID, $attributes)) {
            $attributes[Semconv::SERVICE_INSTANCE_ID] = self::processInstanceId($host);
        }

        return Attrs::otel($attributes);
    }

    private function hostOrNone(): ?string
    {
        if (null === $this->host) {
            // Read at the first point, not at start: a host often sets the
            // global provider after it loads the instrumented code.
            $resource = self::resourceAttributes($this->provider);
            $this->host = null !== $resource && isset($resource[Semconv::SERVICE_INSTANCE_ID])
                ? ''
                : self::hostName($resource);
        }

        return '' === $this->host ? null : $this->host;
    }

    /**
     * The id of this process on the metric points: `host:pid`. The pid tells
     * the workers of one pod apart: they share the pod name, and the SDK cannot
     * tell a single-process server from one with workers (PHP-FPM).
     */
    public static function processInstanceId(string $host): string
    {
        $pid = getmypid();

        return $host.':'.(false === $pid ? '0' : (string) $pid);
    }

    /**
     * The name of the pod or machine that runs this process. The pod name from
     * the resource comes first, with the container name when the resource has
     * one, because a pod can run more than one container. Without it, the
     * hostname: Kubernetes sets the hostname of a container to its pod name,
     * so the value is the pod name there and the machine name elsewhere.
     *
     * @param array<string, mixed>|null $resource
     */
    public static function hostName(?array $resource): string
    {
        if (null !== $resource) {
            $pod = $resource[Semconv::K8S_POD_NAME] ?? null;
            if (\is_string($pod) && '' !== $pod) {
                $container = $resource[Semconv::K8S_CONTAINER_NAME] ?? null;

                return \is_string($container) && '' !== $container ? $pod.'/'.$container : $pod;
            }
        }

        return self::localHostName();
    }

    private static function localHostName(): string
    {
        // The kernel's name first: a name lookup through the network can block.
        $path = '/proc/sys/kernel/hostname';
        if (@is_readable($path)) {
            $name = @file_get_contents($path);
            if (false !== $name && '' !== trim($name)) {
                return trim($name);
            }
        }
        foreach (['HOSTNAME', 'COMPUTERNAME'] as $variable) {
            $name = getenv($variable);
            if (\is_string($name) && '' !== $name) {
                return $name;
            }
        }
        $name = gethostname();

        return \is_string($name) && '' !== $name ? $name : self::UNKNOWN_HOST;
    }

    /**
     * The resource attributes of the provider; null when the provider does not
     * show its resource. The OpenTelemetry SDK keeps the resource in a private
     * property; a property that moves or a provider of another kind gives
     * null, and the caller then names the process itself.
     *
     * @return array<string, mixed>|null
     */
    public static function resourceAttributes(object $provider, int $depth = 0): ?array
    {
        // A provider can wrap the SDK's provider in a property; one more level reaches it.
        if ($depth > 2) {
            return null;
        }
        try {
            $class = new \ReflectionObject($provider);
            do {
                foreach ($class->getProperties() as $property) {
                    if ($property->isStatic() || !$property->isInitialized($provider)) {
                        continue;
                    }
                    $state = $property->getValue($provider);
                    if (!\is_object($state)) {
                        continue;
                    }
                    $found = $state instanceof MeterProviderInterface
                        ? self::resourceAttributes($state, $depth + 1)
                        : self::attributesOfResource($state);
                    if (null !== $found) {
                        return $found;
                    }
                }
                $class = $class->getParentClass();
            } while (false !== $class);
        } catch (\Throwable) {
            return null;
        }

        return null;
    }

    /**
     * @return array<string, mixed>|null
     */
    private static function attributesOfResource(object $holder): ?array
    {
        $short = (new \ReflectionClass($holder))->getShortName();
        if ('ResourceInfo' !== $short || !method_exists($holder, 'getAttributes')) {
            return null;
        }
        $attributes = $holder->getAttributes();
        if (\is_object($attributes) && method_exists($attributes, 'toArray')) {
            $values = $attributes->toArray();
            if (\is_array($values)) {
                $out = [];
                foreach ($values as $key => $value) {
                    $out[(string) $key] = $value;
                }

                return $out;
            }
        }

        return null;
    }

    // --- the cardinality guard -------------------------------------------------

    /**
     * Keep a value the server knows; replace any other with _OTHER. `$known` is
     * null when the set is not known yet (a client before its first listing);
     * then every value passes.
     *
     * A predicate answers for a set that is too large or too lazy to list.
     *
     * @param array<string, true>|(\Closure(string): bool)|null $known
     */
    public static function guard(?string $value, array|\Closure|null $known): ?string
    {
        if (null === $value || null === $known) {
            return $value;
        }
        $hit = $known instanceof \Closure ? $known($value) : isset($known[$value]);

        return $hit ? $value : Semconv::OTHER;
    }

    /**
     * The duration-metric attributes of one message.
     *
     * @param array<string, mixed>                              $spanAttributes
     * @param array<string, true>|(\Closure(string): bool)|null $knownTools
     * @param array<string, true>|(\Closure(string): bool)|null $knownPrompts
     * @param array<string, mixed>                              $domain
     *
     * @return array<string, mixed>
     */
    public static function metricAttributes(array $spanAttributes, array|\Closure|null $knownTools, array|\Closure|null $knownPrompts, array $domain): array
    {
        self::$knownMethods ??= array_fill_keys(Semconv::KNOWN_METHODS, true);
        $out = [];
        $method = $spanAttributes[Semconv::MCP_METHOD_NAME] ?? null;
        if (\is_string($method)) {
            $out[Semconv::MCP_METHOD_NAME] = self::guard($method, self::$knownMethods);
        }
        $tool = $spanAttributes[Semconv::GEN_AI_TOOL_NAME] ?? null;
        if (\is_string($tool)) {
            $out[Semconv::GEN_AI_TOOL_NAME] = self::guard($tool, $knownTools);
        }
        $prompt = $spanAttributes[Semconv::GEN_AI_PROMPT_NAME] ?? null;
        if (\is_string($prompt)) {
            $out[Semconv::GEN_AI_PROMPT_NAME] = self::guard($prompt, $knownPrompts);
        }
        foreach (self::COPIED_KEYS as $key) {
            if (\array_key_exists($key, $spanAttributes)) {
                $out[$key] = $spanAttributes[$key];
            }
        }
        foreach ($domain as $key => $value) {
            $out[$key] = $value;
        }

        return $out;
    }
}
