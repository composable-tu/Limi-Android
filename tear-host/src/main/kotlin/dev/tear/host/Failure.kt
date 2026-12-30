package dev.tear.host

import dev.tear.host.json.JsonArray
import dev.tear.host.json.JsonObject
import dev.tear.host.json.JsonValue
import dev.tear.host.json.JsonWriter
import dev.tear.host.json.equalTo
import dev.tear.host.json.jsonBool
import dev.tear.host.json.jsonInt
import dev.tear.host.json.jsonLong
import dev.tear.host.json.jsonStr
import dev.tear.host.wire.FailureWire

/**
 * A trial failure: an assertion, a mismatch with its expected and observed values, or a known bug.
 *
 * Thrown from a test hook, it reaches tear as an `assert` error carrying [wire]. The engine
 * decides what a known bug means (its --masks): the helper only reports the flag.
 */
public class TestFailure(public val wire: FailureWire) : RuntimeException(wire.message) {
    /** The assertion's name, when it has one. */
    public val name: String?
        get() = wire.name

    public companion object {
        /** Fails with an assertion named [name]. */
        public fun assertion(name: String, message: String? = null): TestFailure {
            require(name.isNotEmpty()) { "an assertion needs a non-empty name" }
            return TestFailure(FailureWire(name = name, message = message ?: name))
        }

        /**
         * Fails because [observed] isn't [expected], under the assertion named [name]. The message
         * reads `observed != expected`, as the Rust helper's does.
         */
        public fun mismatch(
            name: String,
            expected: JsonValue,
            observed: JsonValue,
            message: String? = null,
        ): TestFailure {
            require(name.isNotEmpty()) { "an assertion needs a non-empty name" }
            return TestFailure(
                FailureWire(
                    name = name,
                    message = message ?: (preview(observed) + " != " + preview(expected)),
                    expected = expected,
                    observed = observed,
                ),
            )
        }

        /**
         * Marks the step as a known bug: the engine skips or stops per --masks. The issue that
         * tracks it rides along when given; an empty issue is no issue, as in the Rust helper.
         */
        public fun knownBug(name: String, issue: String? = null): TestFailure {
            require(name.isNotEmpty()) { "knownBug needs a non-empty name" }
            return TestFailure(
                FailureWire(
                    name = name,
                    message = "known bug: " + name,
                    knownBug = true,
                    issue = issue?.takeIf { it.isNotEmpty() },
                ),
            )
        }
    }
}

/**
 * A value an assertion checks: `expect(reply, "the reply").toEqual(expected)`.
 *
 * [toEqual] compares whole JSON values; [toMatch] matches a pattern, where an object pattern
 * checks only the keys it names (and an array pattern's elements match the value's, position for
 * position).
 */
public class Expectation(public val actual: JsonValue, public val name: String) {
    /** Asserts that the value is exactly [expected]. */
    public fun toEqual(expected: JsonValue) {
        if (actual.equalTo(expected)) return
        throw TestFailure.mismatch(name, expected, actual)
    }

    /** Asserts that the value matches [pattern]. */
    public fun toMatch(pattern: JsonValue) {
        if (matchesPattern(actual, pattern)) return
        throw TestFailure(
            FailureWire(
                name = name,
                message = "observed " + preview(actual) + " does not match pattern " + preview(pattern),
                pattern = pattern,
                observed = actual,
            ),
        )
    }
}

/** Asserts on a JSON value: `expect(reply, "the reply").toEqual(expected)`. */
public fun expect(actual: JsonValue, name: String): Expectation {
    require(name.isNotEmpty()) { "expect needs a non-empty name" }
    return Expectation(actual, name)
}

/** Asserts on a string. */
public fun expect(actual: String, name: String): Expectation = expect(jsonStr(actual), name)

/** Asserts on a boolean. */
public fun expect(actual: Boolean, name: String): Expectation = expect(jsonBool(actual), name)

/** Asserts on an integer. */
public fun expect(actual: Int, name: String): Expectation = expect(jsonInt(actual), name)

/** Asserts on a long. */
public fun expect(actual: Long, name: String): Expectation = expect(jsonLong(actual), name)

/** Asserts that [condition] holds; [name] is the failure's identity. */
public fun assertCond(condition: Boolean, name: String, message: String = name) {
    require(name.isNotEmpty()) { "assert needs a non-empty name" }
    if (!condition) throw TestFailure.assertion(name, message)
}

/** Fails the step with an assertion named [name]. */
public fun failTest(name: String, message: String = name): Nothing {
    require(name.isNotEmpty()) { "fail needs a non-empty name" }
    throw TestFailure.assertion(name, message)
}

/** Marks the step as a known bug; the engine skips or stops per --masks. */
public fun knownBug(name: String, issue: String? = null): Nothing {
    throw TestFailure.knownBug(name, issue)
}

/**
 * Whether [actual] matches [pattern]: a primitive pattern compares exactly, an array pattern
 * matches position for position, and an object pattern checks only the keys it names.
 */
public fun matchesPattern(actual: JsonValue, pattern: JsonValue): Boolean = when (pattern) {
    is JsonObject ->
        actual is JsonObject && pattern.entries.all { (key, value) ->
            val observed = actual.entries[key]
            observed != null && matchesPattern(observed, value)
        }
    is JsonArray ->
        actual is JsonArray &&
            actual.items.size == pattern.items.size &&
            pattern.items.indices.all { matchesPattern(actual.items[it], pattern.items[it]) }
    else -> actual.equalTo(pattern)
}

private const val PREVIEW_LIMIT: Int = 2000

/** A value as the assertion messages show it, shortened to keep a message readable. */
internal fun preview(value: JsonValue): String {
    val text = try {
        JsonWriter.write(value)
    } catch (_: Throwable) {
        value.toString()
    }
    return if (text.length <= PREVIEW_LIMIT) text else text.substring(0, PREVIEW_LIMIT) + "\u2026"
}