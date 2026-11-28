// SPDX-License-Identifier: Apache-2.0
/**
 * The few log lines the SDK writes, behind one small interface.
 *
 * The logger names and levels are part of the contract (`spec/fixtures`):
 * `oodle_sdk.mcp.feedback` carries one INFO line per feedback report, and
 * `oodle_sdk.mcp` carries WARNING lines about configuration faults. By
 * default the lines go to the OpenTelemetry `diag` logger, which is silent
 * until the host turns it on; `setLogSink` routes them anywhere else.
 */

import { diag } from "@opentelemetry/api";

export type LogLevel = "INFO" | "WARNING";

export interface LogRecord {
  logger: string;
  level: LogLevel;
  message: string;
}

export type LogSink = (record: LogRecord) => void;

const diagSink: LogSink = (record) => {
  const line = `${record.logger}: ${record.message}`;
  if (record.level === "WARNING") {
    diag.warn(line);
  } else {
    diag.info(line);
  }
};

let sink: LogSink = diagSink;

/** Route the SDK's log lines; `undefined` restores the `diag` default. */
export function setLogSink(next: LogSink | undefined): void {
  sink = next ?? diagSink;
}

export class Logger {
  constructor(readonly name: string) {}

  info(message: string): void {
    sink({ logger: this.name, level: "INFO", message });
  }

  warn(message: string): void {
    sink({ logger: this.name, level: "WARNING", message });
  }
}

/** The name and message of a thrown value, for a log line. */
export function describeError(error: unknown): string {
  if (error instanceof Error) {
    return `${error.name}: ${error.message}`;
  }
  return String(error);
}

/** The class name of a thrown value, for `error.type`. */
export function errorType(error: unknown): string {
  if (error instanceof Error) {
    return error.name || "Error";
  }
  // A thrown plain object or class instance keeps its class name; a thrown
  // primitive has only its type.
  const name = (error as { constructor?: { name?: unknown } } | null)?.constructor?.name;
  if (
    typeof error === "object" &&
    error !== null &&
    typeof name === "string" &&
    name !== "Object"
  ) {
    return name;
  }
  return typeof error;
}

/** The message of a thrown value, for a span status description. */
export function errorMessage(error: unknown): string {
  if (error instanceof Error) {
    return error.message;
  }
  return String(error);
}
