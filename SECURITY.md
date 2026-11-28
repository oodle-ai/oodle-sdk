# Security policy

## Supported versions

The latest minor release of each package receives security fixes.

## Report a vulnerability

Do not open a public issue for a vulnerability.

Use GitHub private vulnerability reporting: open the **Security** tab of this
repository and choose **Report a vulnerability**. Give the package and version,
the steps to reproduce, and the impact you see.

We confirm receipt within three business days and give a fix or a plan within
thirty days.

## What the SDK records

By default the SDK records tool arguments, tool results, prompt arguments and
resource contents on spans. The redaction rules in
[`spec/mcp/attributes.md`](spec/mcp/attributes.md) remove credential-like keys
and binary content, and a limit cuts long values. Redaction by key name cannot
find every secret. If your tools carry sensitive data, turn content capture off
with `capture_content=False` or `OODLE_MCP_CAPTURE_CONTENT=false`, or configure
your OpenTelemetry pipeline to drop the content attributes.
