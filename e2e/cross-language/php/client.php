<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

/*
 * A PHP MCP client, instrumented with Oodle\Sdk\Mcp\OodleMcp.
 *
 * Usage: `client.php <server command...>` spawns the server over stdio; the
 * server process writes its spans to the file named by `E2E_SERVER_SPANS`.
 * `client.php --url URL` connects over streamable HTTP to a server that runs
 * already. The last line on stdout is the JSON of the tool's text result.
 */

require __DIR__.'/vendor/autoload.php';

use Mcp\Client\Client;
use Mcp\Client\Transport\HttpTransport;
use Mcp\Client\Transport\StdioTransport;
use Mcp\Schema\Enum\ProtocolVersion;
use Oodle\Sdk\Mcp\OodleMcp;

[$provider, $options] = E2e\setupTelemetry();
$tracer = $provider->getTracer('e2e');

$command = array_slice($argv, 1);
if ('--url' === ($command[0] ?? null)) {
    $transport = new HttpTransport($command[1]);
} else {
    $env = getenv();
    $env['E2E_SPANS'] = (string) getenv('E2E_SERVER_SPANS');
    $transport = new StdioTransport($command[0], array_slice($command, 1), env: $env);
}

// The initialize handshake, as the clients of the other languages speak it:
// over HTTP it opens a session, which the harness checks.
$client = Client::builder()
    ->setClientInfo('cross-language-php', '1.0.0')
    ->setProtocolVersion(ProtocolVersion::V2025_11_25)
    ->build();
$client->connect(OodleMcp::instrumentClient($transport, options: $options));

$span = $tracer->spanBuilder('e2e client')->startSpan();
$scope = $span->activate();
try {
    $result = $client->callTool('add', ['a' => 2, 'b' => 3, 'intent' => 'add two numbers']);
} finally {
    $scope->detach();
    $span->end();
}
$client->disconnect();
$provider->shutdown();

$text = $result->content[0]->text ?? null;
echo json_encode(['text' => $text, 'isError' => (bool) $result->isError]), "\n";
