<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Tests\Support;

use Oodle\Sdk\Core\Json;
use Oodle\Sdk\Core\Logging;
use Oodle\Sdk\Mcp\ClientCore;
use Oodle\Sdk\Mcp\FeedbackConfig;
use Oodle\Sdk\Mcp\FeedbackReport;
use Oodle\Sdk\Mcp\HttpInfo;
use Oodle\Sdk\Mcp\IntentConfig;
use Oodle\Sdk\Mcp\McpConfig;
use Oodle\Sdk\Mcp\ProviderRequest;
use Oodle\Sdk\Mcp\ServerCore;
use Oodle\Sdk\Mcp\ServerRegistry;
use OpenTelemetry\API\Baggage\Baggage;
use OpenTelemetry\API\Trace\Span;
use OpenTelemetry\API\Trace\SpanKind;
use OpenTelemetry\Context\Context;
use OpenTelemetry\Context\ContextInterface;
use OpenTelemetry\SDK\Trace\ReadableSpanInterface;
use OpenTelemetry\SDK\Trace\SpanDataInterface;

/**
 * The golden-fixture harness: `spec/fixtures/README.md` as code.
 *
 * It builds the providers, drives the core with each exchange item, and
 * matches spans, metrics, log records and hook calls structurally.
 */
final class Harness
{
    /** @var list<SpanDataInterface> */
    public array $spans = [];

    /** @var array<string, SpanDataInterface> */
    public array $byName = [];

    /** @var array<string, list<array{attributes: array<string, mixed>, value: float, sum: ?float}>> */
    public array $metrics = [];

    /** @var list<array{logger: string, level: string, message: string}> */
    public array $logs = [];

    /** @var list<mixed> */
    public array $hookCalls = [];

    /** @var list<mixed> */
    public array $handlerRequests = [];

    /** @var list<mixed> */
    public array $handlerContext = [];

    /** @var list<mixed> */
    public array $sentRequests = [];

    /** @var list<mixed> */
    public array $replies = [];

    /**
     * Span id => the request that opened it, for the invariants every request
     * span must satisfy without a line in the fixture.
     *
     * @var array<string, \stdClass>
     */
    public array $requestOf = [];

    private function __construct(private readonly \stdClass $fixture)
    {
    }

    public static function specDir(): string
    {
        $configured = getenv('OODLE_SDK_SPEC_DIR');

        return \is_string($configured) && '' !== $configured ? $configured : \dirname(__DIR__, 3).'/spec';
    }

    /**
     * @return list<string>
     */
    public static function fixturePaths(): array
    {
        $paths = glob(self::specDir().'/fixtures/*.json');
        $out = [];
        foreach (false === $paths ? [] : $paths as $path) {
            if ('fixture.schema.json' !== basename($path)) {
                $out[] = $path;
            }
        }
        sort($out);

        return $out;
    }

    public static function readFixture(string $path): \stdClass
    {
        $text = file_get_contents($path);
        $fixture = Json::parse(false === $text ? '' : $text);
        if (!$fixture instanceof \stdClass) {
            throw new \RuntimeException($path.' is not a JSON object');
        }

        return $fixture;
    }

    public static function show(mixed $value): string
    {
        return Json::dumps($value);
    }

    // --- structural matching ---------------------------------------------------

    /**
     * @param array<string, SpanDataInterface> $spans
     */
    public static function match(mixed $expected, mixed $actual, string $path, array $spans): void
    {
        if ($expected instanceof \stdClass) {
            $want = Json::entries($expected);
            if (1 === \count($want) && str_starts_with((string) array_key_first($want), '$')) {
                self::matchSpecial($want, $actual, $path, $spans);

                return;
            }
            $got = self::object($actual);
            if (null === $got) {
                throw new MismatchError($path.': expected an object, got '.self::show($actual));
            }
            foreach ($want as $key => $value) {
                if ($value instanceof \stdClass && ['$absent' => true] === Json::entries($value)) {
                    if (\array_key_exists($key, $got)) {
                        throw new MismatchError($path.'.'.$key.': must be absent, got '.self::show($got[$key]));
                    }
                    continue;
                }
                if (!\array_key_exists($key, $got)) {
                    $keys = array_keys($got);
                    sort($keys);
                    throw new MismatchError($path.'.'.$key.': missing (have '.self::show($keys).')');
                }
                self::match($value, $got[$key], $path.'.'.$key, $spans);
            }

            return;
        }
        if (\is_array($expected)) {
            if (!\is_array($actual) || !array_is_list($actual)) {
                throw new MismatchError($path.': expected a list, got '.self::show($actual));
            }
            if (\count($expected) !== \count($actual)) {
                throw new MismatchError($path.': expected '.\count($expected).' items, got '.\count($actual).': '.self::show($actual));
            }
            foreach ($expected as $i => $item) {
                self::match($item, $actual[$i], $path.'['.$i.']', $spans);
            }

            return;
        }
        if (!self::scalarEquals($expected, $actual)) {
            throw new MismatchError($path.': expected '.self::show($expected).', got '.self::show($actual));
        }
    }

    /**
     * An object as a key map: a decoded JSON object or a PHP map.
     *
     * @return array<string, mixed>|null
     */
    private static function object(mixed $value): ?array
    {
        if ($value instanceof \stdClass) {
            return Json::entries($value);
        }
        if (\is_array($value) && ([] === $value || !array_is_list($value))) {
            $out = [];
            foreach ($value as $key => $item) {
                $out[(string) $key] = $item;
            }

            return $out;
        }

        return null;
    }

    public static function scalarEquals(mixed $a, mixed $b): bool
    {
        if ((\is_int($a) || \is_float($a)) && (\is_int($b) || \is_float($b))) {
            return (float) $a === (float) $b;
        }

        return $a === $b;
    }

    /**
     * @param array<string, mixed>             $expected
     * @param array<string, SpanDataInterface> $spans
     */
    private static function matchSpecial(array $expected, mixed $actual, string $path, array $spans): void
    {
        $op = (string) array_key_first($expected);
        $arg = $expected[$op];
        $text = \is_string($actual) ? $actual : null;
        switch ($op) {
            case '$any':
                return;
            case '$absent':
                throw new MismatchError($path.': must be absent');
            case '$regex':
                if (null === $text || 1 !== preg_match('/'.str_replace('/', '\/', (string) Json::str($arg)).'/u', $text)) {
                    throw new MismatchError($path.': '.self::show($actual).' does not match /'.self::show($arg).'/');
                }

                return;
            case '$startsWith':
                if (null === $text || !str_starts_with($text, (string) Json::str($arg))) {
                    throw new MismatchError($path.': '.self::show($actual).' does not start with '.self::show($arg));
                }

                return;
            case '$contains':
                if (null === $text || !str_contains($text, (string) Json::str($arg))) {
                    throw new MismatchError($path.': '.self::show($actual).' does not contain '.self::show($arg));
                }

                return;
            case '$json':
                if (null === $text) {
                    throw new MismatchError($path.': expected a JSON string, got '.self::show($actual));
                }
                self::match($arg, Json::parse($text), $path.'<json>', $spans);

                return;
            case '$length':
                if (null === $text || \Oodle\Sdk\Core\Content::charCount($text) !== $arg) {
                    throw new MismatchError($path.': expected '.self::show($arg).' chars, got '.self::show($actual));
                }

                return;
            case '$traceparentOf':
                $span = $spans[(string) Json::str($arg)] ?? null;
                if (null === $span) {
                    throw new MismatchError($path.': no expected span named '.self::show($arg));
                }
                $sc = $span->getContext();
                $want = '00-'.$sc->getTraceId().'-'.$sc->getSpanId().'-'.($sc->isSampled() ? '01' : '00');
                if ($want !== $actual) {
                    throw new MismatchError($path.': expected traceparent '.$want.', got '.self::show($actual));
                }

                return;
            default:
                throw new MismatchError($path.': unknown matcher '.$op);
        }
    }

    // --- building the core from the fixture --------------------------------------

    private static function errorNamed(string $name, string $message): \Throwable
    {
        return match ($name) {
            'RuntimeError' => new RuntimeError($message),
            'TimeoutError' => new TimeoutError($message),
            default => throw new \InvalidArgumentException('the harness has no error class '.$name),
        };
    }

    /**
     * @return \Closure(ProviderRequest): mixed
     */
    private static function providerFrom(\stdClass $spec): \Closure
    {
        return static function (ProviderRequest $request) use ($spec): mixed {
            if (property_exists($spec, '$raise')) {
                throw self::errorNamed((string) Json::str($spec->{'$raise'}), 'provider failed on purpose');
            }
            if (property_exists($spec, '$return')) {
                return Json::copy($spec->{'$return'});
            }
            $out = [];
            foreach (Json::entries($spec) as $key => $value) {
                if ($value instanceof \stdClass && property_exists($value, '$header')) {
                    $out[$key] = $request->header((string) Json::str($value->{'$header'}));
                } elseif ($value instanceof \stdClass && property_exists($value, '$meta')) {
                    $out[$key] = $request->meta[(string) Json::str($value->{'$meta'})] ?? null;
                } elseif ($value instanceof \stdClass && property_exists($value, '$tool_name')) {
                    $out[$key] = $request->toolName;
                } else {
                    $out[$key] = $value;
                }
            }

            return $out;
        };
    }

    /**
     * @return list<string>
     */
    private static function strings(mixed $value): array
    {
        $out = [];
        foreach (Json::lst($value) ?? [] as $item) {
            $out[] = (string) Json::str($item);
        }

        return $out;
    }

    /**
     * @param \Closure(FeedbackReport): void $hook
     */
    public static function configOf(\stdClass $fixture, \Closure $hook): McpConfig
    {
        $raw = Json::obj(Json::get($fixture, 'config')) ?? new \stdClass();
        $intentRaw = Json::has($raw, 'intent') ? $raw->intent : true;
        if (\is_bool($intentRaw)) {
            $intent = new IntentConfig(enabled: $intentRaw);
        } else {
            $intent = new IntentConfig(
                property: Json::str(Json::get($intentRaw, 'property')) ?? 'intent',
                description: Json::str(Json::get($intentRaw, 'description')),
                excludeTools: self::strings(Json::get($intentRaw, 'exclude_tools')),
                recoverFromJsonArgs: self::strings(Json::get($intentRaw, 'recover_from_json_args')),
            );
        }
        $feedbackRaw = Json::has($raw, 'feedback') ? $raw->feedback : true;
        if (\is_bool($feedbackRaw)) {
            $feedback = new FeedbackConfig(enabled: $feedbackRaw, onFeedback: $hook);
        } else {
            $feedback = new FeedbackConfig(
                reportBug: self::tool($feedbackRaw, 'report_bug'),
                requestFeature: self::tool($feedbackRaw, 'request_feature'),
                team: Json::str(Json::get($feedbackRaw, 'team')),
                emptyReportMessage: Json::str(Json::get($feedbackRaw, 'empty_report_message')),
                bugHint: false !== Json::get($feedbackRaw, 'bug_hint'),
                logReports: false !== Json::get($feedbackRaw, 'log_reports'),
                onFeedback: $hook,
            );
        }
        $capture = Json::get($raw, 'capture_content');
        $definitions = Json::get($raw, 'capture_tool_definitions');
        $max = Json::get($raw, 'max_content_chars');
        $attributes = Json::obj(Json::get($raw, 'attributes'));
        $provider = Json::obj(Json::get($raw, 'attributes_provider'));

        return new McpConfig(
            captureContent: \is_bool($capture) ? $capture : null,
            captureToolDefinitions: \is_bool($definitions) ? $definitions : null,
            maxContentChars: \is_int($max) ? $max : null,
            redactKeys: self::strings(Json::get($raw, 'redact_keys')),
            keepKeys: self::strings(Json::get($raw, 'keep_keys')),
            traceNotifications: true === Json::get($raw, 'trace_notifications'),
            augmentInstructions: false !== Json::get($raw, 'augment_instructions'),
            intent: $intent,
            feedback: $feedback,
            attributes: null === $attributes ? [] : Json::entries($attributes),
            attributesProvider: null === $provider ? null : self::providerFrom($provider),
            baggageAttributes: self::strings(Json::get($raw, 'baggage_attributes')),
            metricAttributes: self::strings(Json::get($raw, 'metric_attributes')),
        );
    }

    private static function tool(mixed $spec, string $key): ?string
    {
        $value = Json::has($spec, $key) ? Json::get($spec, $key) : true;
        if (false === $value) {
            return null;
        }

        return true === $value ? $key : (string) Json::str($value);
    }

    /** The HTTP facts of one exchange item: the fixture's, with the item's on top. */
    public static function itemHttp(\stdClass $fixture, \stdClass $item): ?HttpInfo
    {
        $base = Json::obj(Json::get(Json::get($fixture, 'transport'), 'http'));
        if (null === $base) {
            return null;
        }
        $over = Json::obj(Json::get($item, 'http')) ?? new \stdClass();
        $headers = [];
        foreach ([Json::get($base, 'headers'), Json::get($over, 'headers')] as $source) {
            $source = Json::obj($source);
            if (null !== $source) {
                foreach (Json::entries($source) as $name => $value) {
                    $headers[strtolower($name)] = (string) Json::str($value);
                }
            }
        }
        $peer = Json::has($over, 'peer_address') ? Json::get($over, 'peer_address') : Json::get($base, 'peer_address');

        return new HttpInfo(
            $headers,
            Json::str(Json::get($base, 'http_version')),
            Json::str(Json::get($base, 'url')),
            Json::str($peer),
        );
    }

    public static function transportOf(\stdClass $fixture, \stdClass $item, \Oodle\Sdk\Mcp\SessionState $session): \Oodle\Sdk\Mcp\TransportInfo
    {
        $http = self::itemHttp($fixture, $item);
        $kind = 'stdio' === Json::get(Json::get($fixture, 'transport'), 'kind')
            ? \Oodle\Sdk\Mcp\TransportInfo::STDIO
            : \Oodle\Sdk\Mcp\TransportInfo::STREAMABLE_HTTP;

        // A fixture marks a stateful session with a session id; the hooks
        // derive sessionTask from the same fact (spec/fixtures/README.md).
        return new \Oodle\Sdk\Mcp\TransportInfo($kind, $http, $session, null !== $http && null !== $session->sessionId);
    }

    private static function ambientOf(\stdClass $fixture, Telemetry $telemetry): ContextInterface
    {
        $raw = Json::obj(Json::get($fixture, 'ambient'));
        if (null === $raw || [] === Json::entries($raw)) {
            return Context::getRoot();
        }
        $carrier = [];
        foreach (Json::entries($raw) as $key => $value) {
            $carrier[$key] = (string) Json::str($value);
        }

        return $telemetry->propagator->extract($carrier, null, Context::getRoot());
    }

    // --- running -----------------------------------------------------------------

    public static function run(\stdClass $fixture): self
    {
        $telemetry = new Telemetry();
        $run = new self($fixture);
        Logging::setSink(static function (string $logger, string $level, string $message) use ($run): void {
            $run->logs[] = ['logger' => $logger, 'level' => $level, 'message' => $message];
        });
        try {
            $config = self::configOf($fixture, static function (FeedbackReport $report) use ($run): void {
                $run->hookCalls[] = Json::parse(Json::dumps((object) $report->fields()));
            });
            $serverRaw = Json::obj(Json::get($fixture, 'server')) ?? new \stdClass();
            $tools = self::names(Json::get($serverRaw, 'tools'));
            $prompts = self::names(Json::get($serverRaw, 'prompts'));
            $registry = new ServerRegistry(static fn (): array => $tools, static fn (): array => $prompts, Json::str(Json::get($serverRaw, 'instructions')));
            $http = Json::obj(Json::get(Json::get($fixture, 'transport'), 'http'));
            $session = new \Oodle\Sdk\Mcp\SessionState(null === $http ? null : Json::str(Json::get($http, 'session_id')));
            $exchange = Json::lst(Json::get($fixture, 'exchange')) ?? [];
            $scope = self::ambientOf($fixture, $telemetry)->activate();
            try {
                if ('server' === Json::get($fixture, 'side')) {
                    $core = new ServerCore($config, $registry, $telemetry->options());
                    foreach ($exchange as $item) {
                        \assert($item instanceof \stdClass);
                        $request = Json::copy(Json::get($item, 'request'));
                        \assert($request instanceof \stdClass);
                        $inbound = $core->receive($request, self::transportOf($fixture, $item, $session));
                        $run->requestOf[$inbound->span()->getContext()->getSpanId()] = $request;
                        $inner = $inbound->context()->activate();
                        try {
                            $run->handlerRequests[] = $inbound->dispatch();
                            if (null !== $inbound->dispatch()) {
                                $current = Span::getCurrent();
                                $baggage = new \stdClass();
                                foreach (Baggage::getCurrent()->getAll() as $key => $entry) {
                                    $baggage->{(string) $key} = $entry->getValue();
                                }
                                $run->handlerContext[] = (object) [
                                    'baggage' => $baggage,
                                    'current_span' => $current instanceof ReadableSpanInterface ? $current->getName() : null,
                                    'trace_id' => $current->getContext()->getTraceId(),
                                ];
                            } else {
                                $run->handlerContext[] = null;
                            }
                            $reply = Json::copy(Json::get($item, 'reply'));
                            $run->replies[] = $inbound->complete($reply instanceof \stdClass ? $reply : null);
                        } finally {
                            $inner->detach();
                        }
                    }
                } else {
                    $client = new ClientCore($config, $telemetry->options());
                    foreach ($exchange as $item) {
                        \assert($item instanceof \stdClass);
                        $request = Json::copy(Json::get($item, 'request'));
                        \assert($request instanceof \stdClass);
                        $outbound = $client->send($request, self::transportOf($fixture, $item, $session));
                        $run->requestOf[$outbound->span()->getContext()->getSpanId()] = $request;
                        $inner = $outbound->context()->activate();
                        try {
                            $run->sentRequests[] = $outbound->wire();
                            $reply = Json::copy(Json::get($item, 'reply'));
                            if ($reply instanceof \stdClass && property_exists($reply, 'http_status')) {
                                $status = $reply->http_status;
                                $outbound->failHttp(\is_int($status) ? $status : 0, '');
                                $run->replies[] = null;
                            } elseif ($reply instanceof \stdClass && property_exists($reply, 'transport_error')) {
                                $error = $reply->transport_error;
                                $outbound->fail(self::errorNamed((string) Json::str(Json::get($error, 'type')), Json::str(Json::get($error, 'message')) ?? ''));
                                $run->replies[] = null;
                            } else {
                                $run->replies[] = $outbound->complete($reply instanceof \stdClass ? $reply : null);
                            }
                        } finally {
                            $inner->detach();
                        }
                    }
                }
            } finally {
                $scope->detach();
            }
        } finally {
            Logging::setSink(null);
        }

        $run->spans = $telemetry->finishedSpans();
        foreach ($run->spans as $span) {
            $run->byName[$span->getName()] = $span;
        }
        $run->metrics = $telemetry->metricPoints();
        $telemetry->shutdown();

        return $run;
    }

    /**
     * @return list<string>
     */
    private static function names(mixed $items): array
    {
        $out = [];
        foreach (Json::lst($items) ?? [] as $item) {
            $out[] = (string) Json::str(Json::get($item, 'name'));
        }

        return $out;
    }

    // --- checking the expectations -----------------------------------------------

    public function check(): void
    {
        $expect = Json::obj(Json::get($this->fixture, 'expect')) ?? new \stdClass();
        $lists = [
            'handler_requests' => $this->handlerRequests,
            'sent_requests' => $this->sentRequests,
            'replies' => $this->replies,
            'handler_context' => $this->handlerContext,
        ];
        foreach ($lists as $key => $values) {
            if (property_exists($expect, $key)) {
                self::match($expect->{$key}, $values, $key, $this->byName);
            }
        }
        $this->checkSpans(Json::lst(Json::get($expect, 'spans')) ?? []);
        $this->checkInvariants();
        $this->checkMetrics(Json::lst(Json::get($expect, 'metrics')) ?? []);
        foreach (self::strings(Json::get($expect, 'absent_metrics')) as $name) {
            $points = $this->metrics[$name] ?? [];
            if ([] !== $points) {
                throw new MismatchError('absent_metrics.'.$name.': expected no point, got '.self::show($points));
            }
        }
        if (property_exists($expect, 'log')) {
            $this->checkLogs(Json::lst($expect->log) ?? []);
        }
        if (property_exists($expect, 'feedback_hook')) {
            self::match($expect->feedback_hook, $this->hookCalls, 'feedback_hook', $this->byName);
        }
    }

    private static function traceparentSpanId(mixed $value): ?string
    {
        if (!\is_string($value)) {
            return null;
        }
        $parts = explode('-', $value);
        if (4 === \count($parts) && 16 === \strlen($parts[2]) && str_repeat('0', 16) !== $parts[2]) {
            return strtolower($parts[2]);
        }

        return null;
    }

    /**
     * The span ids of the three contexts a fixture can name.
     *
     * @return array{ambient: ?string, meta: array<string, true>, http: array<string, true>}
     */
    private function contextIds(): array
    {
        $ids = [
            'ambient' => self::traceparentSpanId(Json::get(Json::get($this->fixture, 'ambient'), 'traceparent')),
            'meta' => [],
            'http' => [],
        ];
        foreach (Json::lst(Json::get($this->fixture, 'exchange')) ?? [] as $item) {
            \assert($item instanceof \stdClass);
            $meta = Json::get(Json::get(Json::get($item, 'request'), 'params'), '_meta');
            $metaId = self::traceparentSpanId(Json::get($meta, 'traceparent'));
            if (null !== $metaId) {
                $ids['meta'][$metaId] = true;
            }
            $http = self::itemHttp($this->fixture, $item);
            $httpId = null === $http ? null : self::traceparentSpanId($http->header('traceparent'));
            if (null !== $httpId) {
                $ids['http'][$httpId] = true;
            }
        }

        return $ids;
    }

    /**
     * @param array{ambient: ?string, meta: array<string, true>, http: array<string, true>} $ids
     */
    private static function accepts(array $ids, string $kind, string $spanId): bool
    {
        return match ($kind) {
            'ambient' => $spanId === $ids['ambient'],
            'meta' => isset($ids['meta'][$spanId]),
            default => isset($ids['http'][$spanId]),
        };
    }

    private static function kindName(int $kind): string
    {
        return match ($kind) {
            SpanKind::KIND_SERVER => 'SERVER',
            SpanKind::KIND_CLIENT => 'CLIENT',
            SpanKind::KIND_PRODUCER => 'PRODUCER',
            SpanKind::KIND_CONSUMER => 'CONSUMER',
            default => 'INTERNAL',
        };
    }

    /** What every request span records, so fixtures do not repeat it. */
    private function checkInvariants(): void
    {
        $kind = Json::get(Json::get($this->fixture, 'transport'), 'kind');
        $transport = 'streamable_http' === $kind ? 'tcp' : 'pipe';
        foreach ($this->spans as $span) {
            if (SpanKind::KIND_SERVER !== $span->getKind() && SpanKind::KIND_CLIENT !== $span->getKind()) {
                continue;
            }
            $request = $this->requestOf[$span->getSpanId()] ?? null;
            if (null === $request) {
                throw new MismatchError('span '.self::show($span->getName()).' belongs to no request');
            }
            $attributes = $span->getAttributes()->toArray();
            $want = [
                'mcp.method.name' => Json::get($request, 'method'),
                'network.transport' => $transport,
            ];
            $id = Json::get($request, 'id');
            if (null !== $id) {
                $want['jsonrpc.request.id'] = \is_scalar($id) ? (string) $id : self::show($id);
            } elseif (\array_key_exists('jsonrpc.request.id', $attributes)) {
                throw new MismatchError('span '.self::show($span->getName()).': jsonrpc.request.id on a request without an id');
            }
            foreach ($want as $key => $value) {
                if (($attributes[$key] ?? null) !== $value) {
                    throw new MismatchError('span '.self::show($span->getName()).': invariant '.$key.' expected '.self::show($value).', got '.self::show($attributes[$key] ?? null));
                }
            }
        }
    }

    /**
     * @param list<mixed> $expected
     */
    private function checkSpans(array $expected): void
    {
        if (\count($expected) !== \count($this->spans)) {
            throw new MismatchError('spans: expected '.\count($expected).', got '.\count($this->spans).': '.self::show(array_map(static fn (SpanDataInterface $s): string => $s->getName(), $this->spans)));
        }
        $ids = $this->contextIds();
        foreach ($expected as $i => $want) {
            $span = $this->spans[$i];
            $path = 'spans['.$i.']';
            if ($span->getName() !== Json::get($want, 'name')) {
                throw new MismatchError($path.'.name: expected '.self::show(Json::get($want, 'name')).', got '.self::show($span->getName()));
            }
            if (self::kindName($span->getKind()) !== Json::get($want, 'kind')) {
                throw new MismatchError($path.'.kind: expected '.self::show(Json::get($want, 'kind')).', got '.self::kindName($span->getKind()));
            }
            $status = Json::get($want, 'status');
            $statusName = strtoupper($span->getStatus()->getCode());
            if ($statusName !== Json::get($status, 'code')) {
                throw new MismatchError($path.'.status: expected '.self::show(Json::get($status, 'code')).', got '.$statusName.' ('.self::show($span->getStatus()->getDescription()).')');
            }
            if (Json::has($status, 'description')) {
                self::match(Json::get($status, 'description'), $span->getStatus()->getDescription(), $path.'.status.description', $this->byName);
            }
            if (Json::has($want, 'parent')) {
                $this->checkParent(Json::get($want, 'parent'), $span, $ids, $path);
            }
            if (Json::has($want, 'trace_id')) {
                self::match(Json::get($want, 'trace_id'), $span->getTraceId(), $path.'.trace_id', $this->byName);
            }
            if (Json::has($want, 'links')) {
                $wantLinks = self::strings(Json::get($want, 'links'));
                $got = $span->getLinks();
                if (\count($got) !== \count($wantLinks)) {
                    throw new MismatchError($path.'.links: expected '.self::show($wantLinks).', got '.\count($got).' links');
                }
                foreach ($wantLinks as $j => $kind) {
                    $spanId = $got[$j]->getSpanContext()->getSpanId();
                    if (!self::accepts($ids, $kind, $spanId)) {
                        throw new MismatchError($path.'.links: expected the '.$kind.' span, got '.$spanId);
                    }
                }
            }
            $attributes = $span->getAttributes()->toArray();
            self::match(Json::get($want, 'attributes'), $attributes, $path.'.attributes', $this->byName);
            foreach (self::strings(Json::get($want, 'absent_attributes')) as $key) {
                if (\array_key_exists($key, $attributes)) {
                    throw new MismatchError($path.'.attributes.'.$key.': must be absent, got '.self::show($attributes[$key]));
                }
            }
            if (Json::has($want, 'events')) {
                $events = [];
                foreach ($span->getEvents() as $event) {
                    $events[] = ['name' => $event->getName(), 'attributes' => $event->getAttributes()->toArray()];
                }
                self::match(Json::get($want, 'events'), $events, $path.'.events', $this->byName);
            }
        }
    }

    /**
     * @param array{ambient: ?string, meta: array<string, true>, http: array<string, true>} $ids
     */
    private function checkParent(mixed $want, SpanDataInterface $span, array $ids, string $path): void
    {
        $parent = $span->getParentContext();
        if ('none' === $want) {
            if ($parent->isValid()) {
                throw new MismatchError($path.'.parent: expected none, got '.$parent->getSpanId());
            }
        } elseif (\is_string($want)) {
            if (!$parent->isValid() || !self::accepts($ids, $want, $parent->getSpanId())) {
                throw new MismatchError($path.'.parent: expected the '.$want.' span, got '.($parent->isValid() ? $parent->getSpanId() : 'none'));
            }
        } else {
            // Two spans can share a name; the parent is any one of them.
            $name = Json::str(Json::get($want, 'span'));
            $candidates = [];
            foreach ($this->spans as $candidate) {
                if ($candidate->getName() === $name) {
                    $candidates[$candidate->getSpanId()] = true;
                }
            }
            if (!$parent->isValid() || !isset($candidates[$parent->getSpanId()])) {
                throw new MismatchError($path.'.parent: expected span '.self::show($name).', got '.($parent->isValid() ? $parent->getSpanId() : 'none'));
            }
        }
    }

    /**
     * @param array<string, mixed> $a
     * @param array<string, mixed> $b
     */
    private static function sameAttributes(array $a, array $b): bool
    {
        $keysA = array_keys($a);
        $keysB = array_keys($b);
        sort($keysA);
        sort($keysB);
        if ($keysA !== $keysB) {
            return false;
        }
        foreach ($a as $key => $value) {
            if (!self::scalarEquals($value, $b[$key]) && self::show($value) !== self::show($b[$key])) {
                return false;
            }
        }

        return true;
    }

    /**
     * @param list<mixed> $expected
     */
    private function checkMetrics(array $expected): void
    {
        $named = [];
        foreach ($expected as $want) {
            $name = (string) Json::str(Json::get($want, 'name'));
            $named[$name] = ($named[$name] ?? 0) + 1;
        }
        foreach ($named as $name => $count) {
            $points = $this->metrics[$name] ?? [];
            if (\count($points) !== $count) {
                throw new MismatchError('metrics.'.$name.': expected '.$count.' points, got '.\count($points).': '.self::show($points));
            }
        }
        foreach ($expected as $i => $want) {
            $points = $this->metrics[(string) Json::str(Json::get($want, 'name'))] ?? [];
            $valueKey = Json::has($want, 'count') ? 'count' : 'value';
            $wantValue = Json::get($want, $valueKey);
            $wantAttributes = Json::entries(Json::obj(Json::get($want, 'attributes')) ?? new \stdClass());
            $hit = false;
            foreach ($points as $point) {
                if (self::sameAttributes($point['attributes'], $wantAttributes)
                    && self::scalarEquals($point['value'], $wantValue)
                    && (!Json::has($want, 'sum') || (null !== $point['sum'] && self::scalarEquals($point['sum'], Json::get($want, 'sum'))))) {
                    $hit = true;
                    break;
                }
            }
            if (!$hit) {
                $wantedSum = Json::has($want, 'sum') ? ' and sum '.self::show(Json::get($want, 'sum')) : '';
                throw new MismatchError('metrics['.$i.'] '.self::show(Json::get($want, 'name')).': no point with attributes '.self::show(Json::get($want, 'attributes')).' and '.$valueKey.' '.self::show($wantValue).$wantedSum.'; have '.self::show($points));
            }
        }
    }

    /**
     * @param list<mixed> $expected
     */
    private function checkLogs(array $expected): void
    {
        if (\count($expected) !== \count($this->logs)) {
            throw new MismatchError('log: expected '.\count($expected).' records, got '.\count($this->logs).': '.self::show($this->logs));
        }
        foreach ($expected as $i => $want) {
            $record = $this->logs[$i];
            if ($record['logger'] !== Json::get($want, 'logger')) {
                throw new MismatchError('log['.$i.']: expected logger '.self::show(Json::get($want, 'logger')).', got '.$record['logger']);
            }
            if (Json::has($want, 'level') && $record['level'] !== Json::get($want, 'level')) {
                throw new MismatchError('log['.$i.']: expected level '.self::show(Json::get($want, 'level')).', got '.$record['level']);
            }
            foreach (self::strings(Json::get($want, 'contains')) as $needle) {
                if (!str_contains($record['message'], $needle)) {
                    throw new MismatchError('log['.$i.']: '.self::show($needle).' not in '.self::show($record['message']));
                }
            }
        }
    }
}
