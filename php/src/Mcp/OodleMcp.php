<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use Mcp\Client\Transport\HeaderAwareTransportInterface;
use Mcp\Client\Transport\HttpTransport;
use Mcp\Client\Transport\TransportInterface as ClientTransportInterface;
use Mcp\Server\Builder;
use Mcp\Server\Fiber\FiberContextInterface;
use Oodle\Sdk\Mcp\Hooks\ClientTransport;
use Oodle\Sdk\Mcp\Hooks\EventDispatcher;
use Oodle\Sdk\Mcp\Hooks\FeedbackHandler;
use Oodle\Sdk\Mcp\Hooks\FiberContext;
use Oodle\Sdk\Mcp\Hooks\HeaderAwareClientTransport;
use Oodle\Sdk\Mcp\Hooks\RegistryLoader;
use Oodle\Sdk\Mcp\Hooks\ServerHook;
use Psr\EventDispatcher\EventDispatcherInterface;

/**
 * The hooks of the MCP PHP SDK (`mcp/sdk` 0.10 or later).
 *
 * Server:
 *
 * ```php
 * $builder = Server::builder()->setServerInfo('orders', '1.0.0')->addTool(...);
 * OodleMcp::instrument($builder);
 * $server = $builder->build();
 * ```
 *
 * Client:
 *
 * ```php
 * $client->connect(OodleMcp::instrumentClient(new HttpTransport('https://example.com/mcp')));
 * ```
 *
 * The SDK uses the global providers of the OpenTelemetry API (or the ones in
 * `$options`) and never creates one.
 */
final class OodleMcp
{
    private function __construct()
    {
    }

    /**
     * Instrument the server a builder builds: spans and metrics for each
     * message, the intent argument and the feedback tools.
     *
     * Call it before `build()`, and after `setEventDispatcher()` and
     * `setFiberContext()` when the host sets them: the hook takes the place of
     * both and calls the host's ones. A second call on the same builder gives
     * the first hook back and changes nothing. The hook is the place of the host API
     * (`core()`) and of the HTTP request facts (`middleware()`,
     * `setHttpRequest()`).
     */
    public static function instrument(Builder $builder, ?McpConfig $config = null, ?CoreOptions $options = null): ServerHook
    {
        $dispatcher = self::property($builder, 'eventDispatcher');
        if ($dispatcher instanceof EventDispatcher) {
            // A second call changes nothing: two hooks would give two spans
            // for each message.
            return $dispatcher->hook();
        }
        $fiberContext = self::property($builder, 'fiberContext');
        $registry = new ServerRegistry();
        $core = new ServerCore($config, $registry, $options);
        $hook = new ServerHook($core);
        $builder->setEventDispatcher(new EventDispatcher($hook, $dispatcher instanceof EventDispatcherInterface ? $dispatcher : null));
        $builder->setFiberContext(new FiberContext($hook, $fiberContext instanceof FiberContextInterface ? $fiberContext : null));
        $builder->addRequestHandler(new FeedbackHandler($hook));
        $builder->addLoader(new RegistryLoader($registry));

        return $hook;
    }

    /**
     * Instrument a client transport: give the result to `Client::connect()`.
     *
     * Each request and notification gets a CLIENT span and the trace context
     * in `params._meta`. `$serverUrl` names the server for `server.address`;
     * the streamable HTTP transport gives it without the argument.
     */
    public static function instrumentClient(
        ClientTransportInterface $transport,
        ?McpConfig $config = null,
        ?string $serverUrl = null,
        ?CoreOptions $options = null,
    ): ClientTransportInterface {
        if ($transport instanceof ClientTransport) {
            return $transport;
        }
        $core = new ClientCore($config, $options);
        if (null === $serverUrl && $transport instanceof HttpTransport) {
            $endpoint = self::property($transport, 'endpoint');
            $serverUrl = \is_string($endpoint) ? $endpoint : null;
        }
        $http = $transport instanceof HttpTransport || null !== $serverUrl;
        $info = $http
            ? TransportInfo::http(null === $serverUrl ? null : HttpInfo::forUrl($serverUrl), new SessionState())
            : TransportInfo::stdio(new SessionState());

        return $transport instanceof HeaderAwareTransportInterface
            ? new HeaderAwareClientTransport($core, $transport, $info)
            : new ClientTransport($core, $transport, $info);
    }

    /** A private property of a library object; null when it moved. */
    private static function property(object $object, string $name): mixed
    {
        try {
            $property = new \ReflectionProperty($object, $name);

            return $property->isInitialized($object) ? $property->getValue($object) : null;
        } catch (\ReflectionException) {
            return null;
        }
    }
}
