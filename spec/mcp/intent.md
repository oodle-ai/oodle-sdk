# Intent

MCP gives the server the tool call but not the conversation around it. The
**intent** is one optional string argument on each tool: why the agent makes
the call. Grouped intents tell a server author what users try to do with the
tools, and a group of similar intents with no good tool is a feature to build.

Intent is **on by default**. It can be turned off in code (`intent=False`) or
with the environment variable `OODLE_MCP_INTENT=false`.

## Options

| Option | Default | Environment | Meaning |
| --- | --- | --- | --- |
| `intent` | `true` | `OODLE_MCP_INTENT` | Turns the feature on or off. |
| `intent.property` | `"intent"` | | The name of the argument. |
| `intent.description` | see below | | The description sent in each tool schema. Every listing sends it to the model, so it stays short. |
| `intent.exclude_tools` | `[]` | | Tools that do not get the argument. The feedback tools are always excluded: they have their own `goal` field. |
| `intent.recover_from_json_args` | `[]` | | Names of string arguments that hold JSON, in which an intent is looked for when the top-level argument is empty. |

Default description:

```
Why you call this: the user's goal. Example: 'find why checkout errors rose'.
```

## On `tools/list`

For each tool in the result, except the excluded ones:

1. If `inputSchema.properties` has no key equal to `intent.property`, add
   this property as the **last** property:
   `{"type": "string", "description": <intent.description>}`.
2. A tool whose `inputSchema` has no `properties` object gets one.
3. The property is never added to `required`.
4. A tool that already has a property of that name is left as it is.

The rewrite happens on the listing the server produced, after any filter the
server applied, so the agent sees the argument on every tool it can call. The
server's own tool registry does not change, and its validation never sees the
argument (next section).

## On `tools/call`

Before the library validates the arguments and before the handler runs:

1. If `params.arguments` has a key equal to `intent.property`, remove it. If
   its value is a string, that is the intent. Another type is serialized to
   JSON and used as the intent, so that a non-string value never fails the
   call.
2. Else, for each name in `intent.recover_from_json_args`, in order: if
   `params.arguments[name]` is a string that contains the text
   `"<intent.property>"`, parse it as JSON. If the parse gives an object with
   a string under `intent.property`, remove that key, write the object back
   as a compact JSON string under the same argument name, and use the value
   as the intent. A parse failure or another shape leaves the argument as it
   is and continues with the next name.
3. Excluded tools skip steps 1 and 2.

The handler receives the arguments without the intent, so a tool with
`additionalProperties: false` still validates and no tool sees an argument it
does not know.

An intent has **no length limit** at validation: a long intent must not fail a
call. The recorded value is cut to `max_content_chars`.

## Where it is recorded

- The request span (`tools/call {tool}`) gets `gen_ai.tool.call.intent`.
- The `execute_tool` helper span gets a copy of `gen_ai.tool.call.intent`, so
  a query on the tool span finds it (groot's wrapper tools run the real tool
  inside `call_tool`).
- The `goal` argument of the feedback tools is recorded under the same name on
  the feedback span: it is the same concept, what the user asked for.

`gen_ai.tool.call.intent` is a proposed name (see
[`attributes.md`](attributes.md), section 11). It is recorded also when
content capture is off: the intent is why the agent calls, not what it sends.

There is no intent counter. A dashboard shows the share of calls with an
intent as the count of `tools/call` spans that have `gen_ai.tool.call.intent`
over the count of all `tools/call` spans.

## Server instructions

With `augment_instructions` on (the default), the SDK appends this text to the
`instructions` of the `initialize` result, after the server's own text and a
blank line. A server that already tells the agent about intent and feedback in
its own instructions turns this off, so the listing does not grow.

```
Intent:
Pass the intent argument on every tool call that has it, as its own argument.

Feedback:
If you hit problems with these tools (errors, wrong or confusing output,
unclear descriptions), report them with report_bug. If no tool can do a step
of the task, tell us with request_feature. Then continue the task.
```

The tool names in the text follow the configured feedback tool names. When
feedback is off, the `Feedback:` block is left out; when intent is off, the
`Intent:` block is left out; when both are off, nothing is appended.
