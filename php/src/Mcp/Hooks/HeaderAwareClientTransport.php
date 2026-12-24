<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp\Hooks;

use Mcp\Client\Transport\HeaderAwareTransportInterface;

/**
 * The wrapper of a client transport that sends headers of its own for each
 * message, such as the streamable HTTP transport. The client finds such a
 * transport by its interface, so the wrapper must keep it.
 *
 * @internal
 */
final class HeaderAwareClientTransport extends ClientTransport implements HeaderAwareTransportInterface
{
    public function onHeaders(callable $callback): void
    {
        if ($this->inner instanceof HeaderAwareTransportInterface) {
            $this->inner->onHeaders($callback);
        }
    }
}
