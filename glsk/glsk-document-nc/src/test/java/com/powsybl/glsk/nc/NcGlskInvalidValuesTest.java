/*
 * Copyright (c) 2026, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */

package com.powsybl.glsk.nc;

import com.powsybl.glsk.api.GlskPoint;
import com.powsybl.triplestore.api.PropertyBag;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static com.powsybl.glsk.nc.NcGlskTestUtil.importTestCase;
import static com.powsybl.glsk.nc.NcGlskTestUtil.justAfter;
import static com.powsybl.glsk.nc.NcGlskTestUtil.warningsLoggedBy;
import static com.powsybl.glsk.nc.NcGlskTestUtil.zone;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests of the dates and the numbers of the profiles that are not valid: the value is ignored, with a warning, and the rest of
 * the data remains usable, as with any other constraint. The profiles are in the test cases invalid-values and invalid-dates,
 * valid on 12 August 2029.
 *
 * @author Víctor Cardozo {@literal <victor.cardozo at artelys.com>}
 */
class NcGlskInvalidValuesTest {

    private static final String DAY_START = "2029-08-12T00:00:00Z";
    private static final String NOON = "2029-08-12T12:00:00Z";
    private static final String DAY_END = "2029-08-13T00:00:00Z";

    private static NcGlskDocument document;
    private static List<String> warnings;

    @BeforeAll
    static void importTestCaseOnce() {
        // The numbers are read by the property bags, which report the ones that are not valid
        List<String> bagWarnings = new ArrayList<>();
        List<String> parserWarnings = warningsLoggedBy(NcGlskDatasetParser.class, () -> bagWarnings.addAll(warningsLoggedBy(PropertyBag.class,
            () -> document = assertDoesNotThrow(() -> importTestCase("invalid-values")))));
        warnings = new ArrayList<>(parserWarnings);
        warnings.addAll(bagWarnings);
    }

    private static List<String> periods(String remedialAction) {
        if (!document.getZones().contains(zone(remedialAction))) {
            return List.of();
        }
        return document.getGlskPoints(zone(remedialAction)).stream()
            .sorted(Comparator.comparing(point -> point.getPointInterval().getStart()))
            .map(NcGlskInvalidValuesTest::period)
            .toList();
    }

    private static String period(GlskPoint point) {
        return point.getPointInterval().getStart() + "/" + point.getPointInterval().getEnd();
    }

    private static String period(String start, String end) {
        return Instant.parse(start) + "/" + Instant.parse(end);
    }

    private static void assertWarned(String text) {
        assertTrue(warnings.stream().anyMatch(warning -> warning.contains(text)), () -> "No warning with '" + text + "' in " + warnings);
    }

    @Test
    void aTimePointWithAnInvalidTimeIsIgnored() {
        // The bids have the interpolation none: each time point is only in force at its exact time
        assertEquals(List.of(period(DAY_START, justAfter(DAY_START)), period(NOON, justAfter(NOON))), periods("iv-time-point"));
        assertWarned("Invalid value for property");
    }

    @Test
    void aTimePointWithAnInvalidPriceIsIgnored() {
        // The price is required: the time point of 00:00 is not used
        assertEquals(List.of(period(NOON, justAfter(NOON))), periods("iv-price"));
        assertWarned("Invalid value for property");
    }

    @Test
    void aTimePointWithAnInvalidPowerIsIgnored() {
        // NaN is not a power either (it is a valid double, so it is not reported)
        assertEquals(List.of(period(DAY_START, justAfter(DAY_START))), periods("iv-power"));
    }

    @Test
    void anInvalidParticipationFactorIsIgnoredAndTheBidIsKept() {
        assertEquals(List.of(period(DAY_START, justAfter(DAY_START))), periods("iv-factor"));
        assertWarned("Invalid value for property");
    }

    @Test
    void aTimePointOfAnAvailabilityScheduleWithAnInvalidTimeIsIgnored() {
        // Without any time point, the RA profile applies: the remedial action is available all the day
        assertEquals(List.of(period(DAY_START, DAY_END)), periods("iv-availability"));
        assertWarned("Invalid value for property");
    }

    @Test
    void aProfileWithAnInvalidDateHasNoValidityWindow() {
        NcGlskDocument[] imported = new NcGlskDocument[1];
        List<String> invalidDatesWarnings = warningsLoggedBy(NcGlskDatasetParser.class,
            () -> imported[0] = assertDoesNotThrow(() -> importTestCase("invalid-dates")));
        assertEquals(List.of(), imported[0].getZones());
        assertTrue(invalidDatesWarnings.stream().anyMatch(warning -> warning.contains("Invalid value for property")));
        assertTrue(invalidDatesWarnings.stream().anyMatch(warning -> warning.contains("has no valid validity window")));
    }
}
