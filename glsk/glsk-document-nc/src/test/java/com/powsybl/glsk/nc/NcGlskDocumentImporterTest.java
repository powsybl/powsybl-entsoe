/*
 * Copyright (c) 2026, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.powsybl.glsk.nc;

import com.powsybl.glsk.api.GlskDocument;
import com.powsybl.glsk.api.io.GlskDocumentImporter;
import com.powsybl.glsk.api.io.GlskDocumentImporters;
import com.powsybl.glsk.commons.GlskException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static com.powsybl.glsk.nc.NcGlskTestUtil.zipTestCase;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Smoke tests of the NC GLSK importer: it must be discovered through the ServiceLoader and be able to read the RA and
 * SIS profiles of the test resources without failing.
 *
 * @author Víctor Cardozo {@literal <victor.cardozo at artelys.com>}
 */
class NcGlskDocumentImporterTest {

    private static final String RA_PROFILE = "ProportionalFR_RA.xml";
    private static final String FR_BIDDING_ZONE_EIC = "10YFR-RTE------C";

    @Test
    void importerIsDiscoveredByServiceLoader() {
        GlskDocumentImporter importer = GlskDocumentImporters.findImporter(new ByteArrayInputStream(zipTestCase("proportional-fr")));
        assertInstanceOf(NcGlskDocumentImporter.class, importer);
    }

    @Test
    void canImportNcProfiles() {
        NcGlskDocumentImporter importer = new NcGlskDocumentImporter();
        assertTrue(importer.canImport(new ByteArrayInputStream(zipTestCase("proportional-fr", RA_PROFILE))));
        assertTrue(importer.canImport(new ByteArrayInputStream(zipTestCase("proportional-fr"))));
    }

    private static boolean canImport(String... profiles) {
        return new NcGlskDocumentImporter().canImport(new ByteArrayInputStream(zipTestCase("detection", profiles)));
    }

    @Test
    void cannotImportOtherContent() {
        NcGlskDocumentImporter importer = new NcGlskDocumentImporter();
        assertFalse(importer.canImport(new ByteArrayInputStream("not a zip".getBytes(StandardCharsets.UTF_8))));
        assertFalse(canImport("Detection_NotAnNcProfile.xml"));
    }

    @Test
    void canImportProfilesWhateverTheNameOfTheirFile() {
        assertTrue(canImport("Detection_RA.xml"));
        // The name of the file suggests an RA profile, but its header says otherwise
        assertFalse(canImport("Detection_AE_RA_001.xml"));
    }

    @Test
    void anRaProfileIsRequiredAndTheSisProfileIsOptional() {
        // A SIS profile alone has no remedial action to build a GLSK for
        assertFalse(canImport("Detection_SIS.xml"));
        assertTrue(canImport("Detection_RA.xml", "Detection_SIS.xml"));
    }

    @Test
    void headerKeywordAndCreatorAreRequired() {
        assertFalse(canImport("Detection_NoKeyword.xml"));
        assertFalse(canImport("Detection_NoCreator.xml"));
        assertFalse(canImport("Detection_BlankCreator.xml"));
    }

    @Test
    void profileMustCarryGlskData() {
        assertFalse(canImport("Detection_RA_WithoutRemedialAction.xml"));
        assertFalse(canImport("Detection_SIS_WithoutGlskSchedule.xml"));
    }

    @Test
    void importProportionalFrProfiles() {
        GlskDocument document = GlskDocumentImporters.importGlsk(new ByteArrayInputStream(zipTestCase("proportional-fr")));

        assertInstanceOf(NcGlskDocument.class, document);
        assertEquals(List.of(FR_BIDDING_ZONE_EIC), document.getZones());
        assertEquals(1, document.getGlskPoints(FR_BIDDING_ZONE_EIC).size());
    }

    @Test
    void importRaProfileOnly() {
        NcGlskDocument document = NcGlskDocument.importGlsk(new ByteArrayInputStream(zipTestCase("proportional-fr", RA_PROFILE)));

        assertEquals(List.of(FR_BIDDING_ZONE_EIC), document.getZones());
        assertEquals(1, document.getGlskPoints(FR_BIDDING_ZONE_EIC).size());
    }

    @Test
    void noImporterFoundForUnknownContent() {
        ByteArrayInputStream inputStream = new ByteArrayInputStream("not a zip".getBytes(StandardCharsets.UTF_8));
        GlskException exception = assertThrows(GlskException.class, () -> GlskDocumentImporters.importGlsk(inputStream));
        assertEquals(GlskDocumentImporters.NO_IMPORTER_FOUND_FOR_THIS_FILE, exception.getMessage());
    }

    /**
     * The marker of the remedial actions is searched in the whole profile, which is read by blocks: it is found wherever it is,
     * also when it is split between two blocks.
     */
    @Test
    void remedialActionIsFoundWhereverItIsInTheProfile() throws IOException {
        // Without the comment of the file, which names a remedial action before the end of the header
        String profile = resourceText("Detection_RA.xml").replaceFirst("<!--.*?-->\\R", "");
        int endOfModel = profile.indexOf("</md:FullModel>") + "</md:FullModel>".length();
        int marker = profile.indexOf("CountertradeRemedialAction");
        for (int blockEnd : new int[] {NcGlskDocumentImporter.HEADER_SIZE, 2 * NcGlskDocumentImporter.HEADER_SIZE, 5 * NcGlskDocumentImporter.HEADER_SIZE}) {
            for (int shift = -30; shift <= 2; shift++) {
                // The padding is a comment, 10 characters longer than its content
                String padded = withPadding(profile, endOfModel, blockEnd + shift - marker - 10);
                assertTrue(new NcGlskDocumentImporter().canImport(new ByteArrayInputStream(zipProfile(padded))), "Marker around " + (blockEnd + shift));
            }
        }
    }

    @Test
    void aLargeProfileWithoutRemedialActionIsNotImported() throws IOException {
        String profile = resourceText("Detection_RA_WithoutRemedialAction.xml");
        String padded = withPadding(profile, profile.indexOf("</md:FullModel>") + "</md:FullModel>".length(), 300_000);
        assertFalse(new NcGlskDocumentImporter().canImport(new ByteArrayInputStream(zipProfile(padded))));
    }

    private static String resourceText(String profile) throws IOException {
        try (InputStream stream = NcGlskDocumentImporterTest.class.getResourceAsStream("/profiles/detection/" + profile)) {
            return new String(Objects.requireNonNull(stream).readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String withPadding(String profile, int position, int size) {
        return profile.substring(0, position) + "<!-- " + "x".repeat(Math.max(size, 0)) + " -->\n" + profile.substring(position);
    }

    private static byte[] zipProfile(String profile) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("profile.xml"));
            zip.write(profile.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    /**
     * The name of an entry of the archive is not used to read the profile: whatever it is, the profile is imported as with
     * any other name, and the name cannot alter the queries.
     */
    @Test
    void standardEntryNamesAreImported() throws IOException {
        assertProfilesImported("RA_SIS.xml", "SIS_RA.xml");
        assertProfilesImported("20290812T0000Z_1D_REE_RA_001.xml", "20290812T0000Z_1D_REE_SIS_001.xml");
    }

    @Test
    void maliciousEntryNamesCannotAlterTheImport() throws IOException {
        assertProfilesImported("foo> . SELECT * WHERE { ?s ?p ?o } .xml", "bar>\"} UNION { ?s ?p ?o } #.xml");
        assertProfilesImported("a/../b.xml", "../../etc/passwd.xml");
        assertProfilesImported("a b (1).xml", "c\\d.xml");
    }

    @Test
    void entriesWithTheSameNameInDifferentFoldersAreBothImported() throws IOException {
        assertProfilesImported("one/profile.xml", "two/profile.xml");
    }

    private static void assertProfilesImported(String raEntryName, String sisEntryName) throws IOException {
        byte[] archive = zipEntries(raEntryName, testCaseFile("proportional-fr", RA_PROFILE), sisEntryName, testCaseFile("proportional-fr", "ProportionalFR_SIS.xml"));

        assertTrue(new NcGlskDocumentImporter().canImport(new ByteArrayInputStream(archive)), "canImport with " + raEntryName);
        NcGlskDocument document = NcGlskDocument.importGlsk(new ByteArrayInputStream(archive));
        NcGlskDocument reference = NcGlskDocument.importGlsk(new ByteArrayInputStream(zipTestCase("proportional-fr")));
        assertEquals(List.of(FR_BIDDING_ZONE_EIC), document.getZones(), "Import with " + raEntryName);
        assertEquals(reference.getGlskPoints(FR_BIDDING_ZONE_EIC).size(), document.getGlskPoints(FR_BIDDING_ZONE_EIC).size());
        assertEquals(reference.getInstantStart(), document.getInstantStart());
        assertEquals(reference.getInstantEnd(), document.getInstantEnd());
    }

    private static byte[] testCaseFile(String testCase, String file) throws IOException {
        try (InputStream stream = NcGlskDocumentImporterTest.class.getResourceAsStream("/profiles/" + testCase + "/" + file)) {
            return Objects.requireNonNull(stream).readAllBytes();
        }
    }

    private static byte[] zipEntries(String firstName, byte[] firstContent, String secondName, byte[] secondContent) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry(firstName));
            zip.write(firstContent);
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry(secondName));
            zip.write(secondContent);
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }
}
