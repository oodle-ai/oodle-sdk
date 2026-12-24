# oodle-ai/sdk (PHP)

OpenTelemetry instrumentation for [Model Context Protocol](https://modelcontextprotocol.io)
servers and clients built on the
[MCP PHP SDK](https://github.com/modelcontextprotocol/php-sdk) (`mcp/sdk`),
with agent intent and agent feedback. Part of the
[Oodle SDK](https://github.com/oodle-ai/oodle-sdk); the Python package is
[`oodle-sdk`](https://pypi.org/project/oodle-sdk/), the TypeScript package is
`@oodle-ai/sdk` and the Java package is `ai.oodle:oodle-sdk`.

- One `SERVER` span per request and one `CLIENT` span per call, named and
  labeled by the
  [OpenTelemetry GenAI conventions for MCP](https://github.com/open-telemetry/semantic-conventions-genai/blob/main/docs/gen-ai/mcp.md),
  and the `mcp.*.operation.duration`, `mcp.*.session.duration`,
  `mcp.*.request.size` and `mcp.*.response.size` metrics.
- Trace context from the client to the server in `params._meta`: an agent's
  prompt and every tool call it makes are one trace, also over stdio and
  across languages.
- An optional `intent` argument on each tool (`gen_ai.tool.call.intent`) and
  the `report_bug` and `request_feature` tools (`gen_ai.feedback.*`).
- Works with `mcp/sdk` 0.10 and later, servers and clients, over stdio and
  streamable HTTP, on both the 2025-11-25 protocol and the 2026-07-28
  protocol. PHP 8.2 and later.

The package is developed in
[`oodle-ai/oodle-sdk`](https://github.com/oodle-ai/oodle-sdk) (folder
`php/`). [`oodle-ai/oodle-sdk-php`](https://github.com/oodle-ai/oodle-sdk-php)
is a read-only copy for Composer: send issues and pull requests to
`oodle-ai/oodle-sdk`.

## Install

```sh
composer require oodle-ai/sdk mcp/sdk open-telemetry/sdk open-telemetry/exporter-otlp
```

The package depends on `open-telemetry/api` only. It never creates a tracer
or meter provider: set up the OpenTelemetry SDK as usual (for example with
`OTEL_PHP_AUTOLOAD_ENABLED=true` and the `OTEL_*` variables), or give the
providers in `CoreOptions`.

## Quickstart

```php
use Mcp\Server\Server;
use Oodle\Sdk\Mcp\FeedbackConfig;
use Oodle\Sdk\Mcp\McpConfig;
use Oodle\Sdk\Mcp\OodleMcp;

$builder = Server::builder()
    ->setServerInfo('weather', '1.0.0')
    ->addTool(static fn (string $city): string => forecast($city), 'forecast', 'The forecast for a city.');

// One call, before build(): spans, metrics, the intent argument and the
// feedback tools.
OodleMcp::instrument($builder, new McpConfig(
    feedback: new FeedbackConfig(team: 'the weather team'),
));

$builder->build()->run($transport);
```

Call `instrument` after `setEventDispatcher()` and `setFiberContext()` when
the server sets them: the hook takes their place and calls them. A second
call on the same builder gives the first hook back and changes nothing.

A client wraps its transport:

```php
use Mcp\Client\Client;
use Mcp\Client\Transport\HttpTransport;
use Oodle\Sdk\Mcp\OodleMcp;

$client = Client::builder()->setClientInfo('my-agent', '1.0')->build();
$client->connect(OodleMcp::instrumentClient(new HttpTransport('https://example.com/mcp')));
$client->callTool('forecast', ['city' => 'Pune']);
```

### HTTP

The events of the MCP PHP SDK do not carry the HTTP request. Under a web
server SAPI (PHP-FPM, Apache, `php -S`) the hook reads the request from
`$_SERVER`, so nothing more is necessary. A server that runs its own HTTP
loop on the command line gives the hook each PSR-7 request, through the
PSR-15 middleware of the streamable HTTP transport or directly:

```php
$hook = OodleMcp::instrument($builder);
$transport = new StreamableHttpTransport($request, $factory, $factory, middleware: [$hook->middleware()]);
// or: $hook->setHttpRequest($request);
```

The HTTP facts give the request headers to the attributes provider
(`$request->headers`, names in lowercase) and the span its
`client.address` (also behind a proxy, from `Forwarded` and
`X-Forwarded-For`) and `user_agent.original`. When an HTTP instrumentation made
a span for the request, the MCP span links to it.

## Configuration

The names are the ones of the root README in `camelCase`, as named
arguments of `McpConfig`: `captureContent`, `captureToolDefinitions`,
`maxContentChars`, `redactKeys`,
`keepKeys`, `traceNotifications`, `augmentInstructions`, `intent`
(`IntentConfig`), `feedback` (`FeedbackConfig`), `attributes`,
`attributesProvider`, `baggageAttributes` and `metricAttributes`. The
environment variables are the same, and as in the other languages they can
only turn a feature off.

```php
new McpConfig(
    attributes: ['deployment.environment.name' => 'production'],
    attributesProvider: static fn (ProviderRequest $request): array => [
        'example.tenant' => $request->headers['x-tenant'] ?? 'unknown',
    ],
    metricAttributes: ['example.tenant'],
);
```

An `attributesProvider` that throws or returns a bad value never fails the
call; the span then has no attributes from it.

## Hosts that run tools behind a wrapper

A host whose agent reaches the real tools through one wrapper tool gets one
request span named after the wrapper. The hook that `instrument` returns
gives the core:

```php
$core = OodleMcp::instrument($builder, $config)->core();

// In the handler of the wrapper tool:
$intent = $core->intent()->take($tool, $args);  // an intent inside the nested arguments
if (null !== $intent) {
    $core->setIntent($intent);
}
if ($core->feedback()->isFeedbackTool($tool)) {
    // A feedback tool reached through the wrapper: the same span, counter,
    // log line and hook as a direct call.
    return $core->recordFeedback($tool, $args);
}

return $core->toolSpan($tool, $args, static function (ToolRun $run) use ($tool, $args): mixed {
    $result = runTool($tool, $args);  // one execute_tool span per real tool
    $run->setResult($result);

    return $result;
});
```

`Oodle\Sdk\Semconv` names every attribute, event and metric the SDK
records, so a host that reads or writes them imports them from one place.

## The core

`ServerCore` and `ClientCore` in `Oodle\Sdk\Mcp` do not import the MCP
library. A hook for another library gives the core each JSON-RPC message as
a decoded object with a `TransportInfo` (one `SessionState` per
connection), runs the handler in `$inbound->context()`, and gives the core
the reply:

```php
$inbound = $core->receive($message, TransportInfo::stdio($session));
$scope = $inbound->context()->activate();
try {
    $reply = null === $inbound->dispatch() ? $inbound->answer() : handle($inbound->dispatch());
} finally {
    $scope->detach();
}
$wireReply = $inbound->complete($reply);
```

## Logging

The SDK writes one INFO line per feedback report (logger
`oodle_sdk.mcp.feedback`) and WARNING lines about configuration faults and
about faults of its own (logger `oodle_sdk.mcp`), through `error_log` by
default. `Logging::setLogger($psr3Logger)` sends them to a PSR-3 logger.
A fault in the SDK never fails a call: the message then goes through
without a span, and the SDK logs the fault at most once a minute.

## Develop

```
cd php
composer update
vendor/bin/phpunit                       # fixtures, unit tests, live tests
vendor/bin/php-cs-fixer fix --dry-run    # format (without --dry-run it fixes)
vendor/bin/phpstan analyse --memory-limit=1G
vendor/bin/phpstan analyse --memory-limit=1G -c phpstan.tests.neon
composer update --prefer-lowest --prefer-stable && vendor/bin/phpunit
```

Work in a checkout of `oodle-ai/oodle-sdk`: the tests read the spec beside
this folder. `FixturesTest` runs every golden fixture in `../spec/fixtures`; change a
fixture before you change behaviour. The live tests in `tests/Live` run a
real server of the MCP PHP SDK over streamable HTTP in the same process,
and real clients over stdio with a server process.

## License

Apache License 2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE).
