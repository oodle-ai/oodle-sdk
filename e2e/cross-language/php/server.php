<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

/*
 * A PHP MCP server, instrumented with Oodle\Sdk\Mcp\OodleMcp.
 *
 * Over stdio by default. Under the PHP built-in web server (`php -S`) it
 * answers each streamable HTTP request at `/mcp`; the sessions live in files,
 * because each request runs in a new PHP process.
 */

require __DIR__.'/vendor/autoload.php';

use Mcp\Server\Server;
use Mcp\Server\Session\FileSessionStore;
use Mcp\Server\Transport\StdioTransport;
use Mcp\Server\Transport\StreamableHttpTransport;
use Nyholm\Psr7\Factory\Psr17Factory;
use Nyholm\Psr7Server\ServerRequestCreator;
use Oodle\Sdk\Mcp\OodleMcp;

[$provider, $options] = E2e\setupTelemetry();

$builder = Server::builder()
    ->setServerInfo('cross-language', '1.0.0')
    ->addTool(static fn (int $a, int $b): int => $a + $b, 'add', 'Add two numbers.');

$http = 'cli-server' === \PHP_SAPI;
if ($http) {
    $builder->setSession(new FileSessionStore(sys_get_temp_dir().'/oodle-e2e-sessions-'.getenv('E2E_SESSION_KEY')));
}

OodleMcp::instrument($builder, options: $options);
$server = $builder->build();

try {
    if ($http) {
        $factory = new Psr17Factory();
        $request = (new ServerRequestCreator($factory, $factory, $factory, $factory))->fromGlobals();
        $response = $server->run(new StreamableHttpTransport($request, $factory, $factory));
        http_response_code($response->getStatusCode());
        foreach ($response->getHeaders() as $name => $values) {
            foreach ($values as $value) {
                header($name.': '.$value, false);
            }
        }
        $body = $response->getBody();
        while (!$body->eof()) {
            echo $body->read(8192);
            flush();
        }
    } else {
        $server->run(new StdioTransport());
    }
} finally {
    $provider->shutdown();
}
