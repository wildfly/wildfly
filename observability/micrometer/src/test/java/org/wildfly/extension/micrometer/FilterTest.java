/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.extension.micrometer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.config.MeterFilterReply;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.wildfly.extension.observability.shared.FilterModel;
import org.wildfly.extension.observability.shared.FilterModel.Condition;
import org.wildfly.extension.observability.shared.FilterModel.Field;
import org.wildfly.extension.observability.shared.FilterModel.Outcome;

public class FilterTest {

    private static final Meter.Id JVM_MEMORY = new Meter.Id("jvm.memory.used",
            Tags.of("env", "prod"), null, null, Meter.Type.GAUGE);
    private static final Meter.Id HTTP_SERVER = new Meter.Id("http.server.requests",
            Tags.of("method", "GET", "status", "200"), null, null, Meter.Type.COUNTER);

    /**
     * Verifies that exact accept rules override a blanket reject rule while every other meter is blocked.
     */
    @Test
    public void testRejectAllExceptAllowedMeters() {
        List<FilterModel> filters = List.of(
                new FilterModel(Outcome.REJECT, Field.METER_NAME, Condition.MATCHES, false, ".*"),
                new FilterModel(Outcome.ACCEPT, Field.METER_NAME, Condition.EQUALS, false, "jvm.memory.used"),
                new FilterModel(Outcome.ACCEPT, Field.METER_NAME, Condition.EQUALS, false, "http.server.requests"));

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        // Mimic how filters are registered in MicrometerService.registerMeterFilters()
        filters.stream().filter(filter -> filter.outcome() == Outcome.ACCEPT)
                .map(FilterTest::toMeterFilter).forEach(registry.config()::meterFilter);
        filters.stream().filter(filter -> filter.outcome() == Outcome.REJECT)
                .map(FilterTest::toMeterFilter).forEach(registry.config()::meterFilter);

        registry.counter("jvm.memory.used");
        registry.counter("jvm.memory.max");
        registry.counter("http.server.requests");
        registry.counter("unrelated.metric");

        assertNotNull(registry.find("jvm.memory.used").counter());
        assertNull(registry.find("jvm.memory.max").counter());
        assertNotNull(registry.find("http.server.requests").counter());
        assertNull(registry.find("unrelated.metric").counter());
    }

    static MeterFilter toMeterFilter(FilterModel filter) {
        Predicate<Meter.Id> predicate = id ->
                filter.matches(id.getName(), meterType(id), id.getTags().stream()
                        .collect(Collectors.toMap(Tag::getKey, Tag::getValue)));
        return switch (filter.outcome()) {
            case ACCEPT -> MeterFilter.accept(predicate);
            case REJECT -> MeterFilter.deny(predicate);
        };
    }

    private static String meterType(Meter.Id id) {
        return id.getType().name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    @Test
    public void testToMeterFilterReturnsNonNull() {
        FilterModel filter = new FilterModel(Outcome.REJECT, Field.METER_NAME, Condition.EQUALS, false, "test");
        assertNotNull(toMeterFilter(filter));
    }

    @Test
    public void testRejectMatchProducesDeny() {
        FilterModel filter = new FilterModel(Outcome.REJECT, Field.METER_NAME, Condition.STARTS_WITH, false, "jvm.");
        MeterFilter mf = toMeterFilter(filter);
        assertEquals(MeterFilterReply.DENY, mf.accept(JVM_MEMORY));
    }

    @Test
    public void testRejectNoMatchProducesNeutral() {
        FilterModel filter = new FilterModel(Outcome.REJECT, Field.METER_NAME, Condition.STARTS_WITH, false, "jvm.");
        MeterFilter mf = toMeterFilter(filter);
        assertEquals(MeterFilterReply.NEUTRAL, mf.accept(HTTP_SERVER));
    }

    @Test
    public void testAcceptMatchProducesAccept() {
        FilterModel filter = new FilterModel(Outcome.ACCEPT, Field.METER_NAME, Condition.STARTS_WITH, false, "http.");
        MeterFilter mf = toMeterFilter(filter);
        assertEquals(MeterFilterReply.ACCEPT, mf.accept(HTTP_SERVER));
    }

    @Test
    public void testAcceptNoMatchProducesNeutral() {
        FilterModel filter = new FilterModel(Outcome.ACCEPT, Field.METER_NAME, Condition.STARTS_WITH, false, "http.");
        MeterFilter mf = toMeterFilter(filter);
        assertEquals(MeterFilterReply.NEUTRAL, mf.accept(JVM_MEMORY));
    }

    @Test
    public void testNegateInvertsBeforeOutcome() {
        FilterModel filter = new FilterModel(Outcome.REJECT, Field.METER_NAME, Condition.STARTS_WITH, true, "jvm.");
        MeterFilter mf = toMeterFilter(filter);
        assertEquals(MeterFilterReply.NEUTRAL, mf.accept(JVM_MEMORY));
        assertEquals(MeterFilterReply.DENY, mf.accept(HTTP_SERVER));
    }

    @Test
    public void testMeterTypeFilterUsesGenericType() {
        FilterModel filter = new FilterModel(Outcome.REJECT, Field.METER_TYPE, Condition.EQUALS, false, "gauge");
        MeterFilter meterFilter = toMeterFilter(filter);

        assertEquals(MeterFilterReply.DENY, meterFilter.accept(JVM_MEMORY));
        assertEquals(MeterFilterReply.NEUTRAL, meterFilter.accept(HTTP_SERVER));
    }

    @Test
    public void testMatchesConditionUsesCompiledPattern() {
        FilterModel filter = new FilterModel(Outcome.REJECT, Field.METER_NAME, Condition.MATCHES, false,
                "http\\..*\\.requests");
        MeterFilter meterFilter = toMeterFilter(filter);

        assertEquals(MeterFilterReply.DENY, meterFilter.accept(HTTP_SERVER));
        assertEquals(MeterFilterReply.NEUTRAL, meterFilter.accept(JVM_MEMORY));
    }

    /**
     * Verifies that the Micrometer adapter preserves every supported field, condition, outcome, and negate combination.
     */
    @Test
    public void testAllFilterCombinations() {
        for (Field field : Field.values()) {
            for (Condition condition : Condition.values()) {
                for (Outcome outcome : Outcome.values()) {
                    for (boolean negate : new boolean[]{false, true}) {
                        FilterModel filter = new FilterModel(outcome, field, condition, negate,
                                matchingValue(field, condition));
                        MeterFilter meterFilter = toMeterFilter(filter);
                        boolean matches = !negate;
                        MeterFilterReply expected = expectedReply(outcome, matches);

                        assertEquals(expected, meterFilter.accept(HTTP_SERVER),
                                field + "/" + condition + "/" + outcome + "/negate=" + negate);
                    }
                }
            }
        }
    }

    /**
     * Returns a value that matches the selected field and condition on {@link #HTTP_SERVER}.
     *
     * @param field the field being tested
     * @param condition the condition being tested
     * @return a matching filter value
     */
    private static String matchingValue(Field field, Condition condition) {
        return switch (field) {
            case METER_NAME -> switch (condition) {
                case STARTS_WITH -> "http";
                case ENDS_WITH -> "requests";
                case CONTAINS -> "server";
                case EQUALS -> "http.server.requests";
                case MATCHES -> "http\\..*\\.requests";
            };
            case METER_TYPE -> "counter";
            case TAG_NAME -> switch (condition) {
                case STARTS_WITH -> "met";
                case ENDS_WITH -> "hod";
                case CONTAINS -> "etho";
                case EQUALS -> "method";
                case MATCHES -> "met.*";
            };
            case TAG_VALUE -> switch (condition) {
                case STARTS_WITH -> "GE";
                case ENDS_WITH -> "00";
                case CONTAINS -> "E";
                case EQUALS -> "GET";
                case MATCHES -> "G.*";
            };
        };
    }

    /**
     * Converts a filter outcome and match result to the Micrometer response expected from the adapter.
     *
     * @param outcome the configured filter outcome
     * @param matches whether the filter predicate matches
     * @return the expected Micrometer filter response
     */
    private static MeterFilterReply expectedReply(Outcome outcome, boolean matches) {
        if (!matches) {
            return MeterFilterReply.NEUTRAL;
        }
        return outcome == Outcome.ACCEPT ? MeterFilterReply.ACCEPT : MeterFilterReply.DENY;
    }
}
