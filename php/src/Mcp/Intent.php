<?php

// SPDX-License-Identifier: Apache-2.0

declare(strict_types=1);

namespace Oodle\Sdk\Mcp;

use Oodle\Sdk\Core\Json;

/**
 * The intent argument: into the tool schemas, out of the call arguments.
 *
 * The contract is `spec/mcp/intent.md`.
 */
final class Intent
{
    /** @var array<string, true> */
    private readonly array $excluded;

    /**
     * @param list<string> $alwaysExcluded
     */
    public function __construct(private readonly IntentSettings $config, array $alwaysExcluded)
    {
        $this->excluded = array_fill_keys([...$config->excludeTools, ...$alwaysExcluded], true);
    }

    public function enabled(): bool
    {
        return $this->config->enabled;
    }

    public function property(): string
    {
        return $this->config->property;
    }

    public function appliesTo(?string $toolName): bool
    {
        return $this->config->enabled && null !== $toolName && !isset($this->excluded[$toolName]);
    }

    /**
     * Add the optional property to each tool schema in a tools/list result.
     *
     * @param list<mixed> $tools
     *
     * @return list<mixed>
     */
    public function addToListing(array $tools): array
    {
        if (!$this->config->enabled) {
            return $tools;
        }
        $out = [];
        foreach ($tools as $tool) {
            $object = Json::obj($tool);
            if (null === $object || !$this->appliesTo(Json::str(Json::get($object, 'name')))) {
                $out[] = $tool;
                continue;
            }
            $schema = Json::obj(Json::get($object, 'inputSchema'));
            if (null === $schema) {
                $schema = new \stdClass();
                $schema->type = 'object';
            }
            $properties = Json::obj(Json::get($schema, 'properties')) ?? new \stdClass();
            if (property_exists($properties, $this->config->property)) {
                $out[] = $tool;
                continue;
            }
            // Last, so the model reads the tool's own arguments first.
            $property = new \stdClass();
            $property->type = 'string';
            $property->description = $this->config->description;
            $properties->{$this->config->property} = $property;
            $schema->properties = $properties;
            $object->inputSchema = $schema;
            $out[] = $object;
        }

        return $out;
    }

    /**
     * Remove the intent from the arguments, in place, and give it; null when
     * there is none. A wrapper tool that finds an intent inside its nested
     * arguments calls this, then {@see ServerCore::setIntent()}.
     */
    public function take(?string $toolName, \stdClass $args): ?string
    {
        if (!$this->appliesTo($toolName)) {
            return null;
        }
        $prop = $this->config->property;
        if (property_exists($args, $prop)) {
            $value = $args->{$prop};
            unset($args->{$prop});

            // A non-string intent must not fail the call; keep what the agent sent, as text.
            return \is_string($value) ? $value : Json::dumps($value);
        }

        return $this->fromJsonArguments($args);
    }

    private function fromJsonArguments(\stdClass $args): ?string
    {
        $prop = $this->config->property;
        $marker = '"'.$prop.'"';
        foreach ($this->config->recoverFromJsonArgs as $name) {
            $value = Json::str(Json::get($args, $name));
            if (null === $value || !str_contains($value, $marker)) {
                continue;
            }
            try {
                $parsed = Json::obj(Json::parse($value));
            } catch (\JsonException) {
                continue;
            }
            if (null === $parsed) {
                continue;
            }
            $intent = Json::str(Json::get($parsed, $prop));
            if (null !== $intent) {
                unset($parsed->{$prop});
                $args->{$name} = Json::dumps($parsed);

                return $intent;
            }
        }

        return null;
    }
}
