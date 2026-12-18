/*
 * Copyright (c) 2026, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.powsybl.glsk.nc;

import com.powsybl.glsk.api.GlskDocument;
import com.powsybl.glsk.api.GlskPoint;
import com.powsybl.glsk.api.util.ZonalDataChronologyFromGlskDocument;
import com.powsybl.glsk.api.util.ZonalDataFromGlskDocument;
import com.powsybl.glsk.api.util.converters.GlskPointScalableConverter;
import com.powsybl.glsk.commons.GlskException;
import com.powsybl.glsk.commons.ZonalData;
import com.powsybl.glsk.commons.ZonalDataChronology;
import com.powsybl.iidm.modification.scalable.Scalable;
import com.powsybl.iidm.network.Network;
import com.powsybl.triplestore.api.TripleStore;
import com.powsybl.triplestore.api.TripleStoreFactory;
import org.apache.commons.lang3.SystemUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * NC Profile GLSK Document implementation.
 * Imports GLSK data from NC Profiles (RA + SIS) in ZIP format.
 *
 * @author Víctor Cardozo {@literal <victor.cardozo@artelys.com>}
 */
public final class NcGlskDocument implements GlskDocument {

    private static final Logger LOGGER = LoggerFactory.getLogger(NcGlskDocument.class);
    // The suffix .xml is needed: the triple store guesses the format of the RDF from the name of the context
    private static final String CONTEXT_NAME_FORMAT = "ncProfile%04d.xml";

    /**
     * GLSK points grouped by zone (EIC code)
     */
    private final Map<String, List<GlskPoint>> glskPointsByZone;

    /**
     * Document validity start instant, null if no profile declares a validity window
     */
    private final Instant instantStart;

    /**
     * Document validity end instant, null if no profile declares a validity window
     */
    private final Instant instantEnd;

    /**
     * Private constructor - use importGlsk() static method
     */
    private NcGlskDocument(Map<String, List<GlskPoint>> glskPointsByZone, Instant instantStart, Instant instantEnd) {
        this.glskPointsByZone = glskPointsByZone;
        this.instantStart = instantStart;
        this.instantEnd = instantEnd;
    }

    /**
     * Import GLSK document from NC Profiles ZIP file.
     *
     * @param zipInputStream Input stream of ZIP file containing RA and SIS profiles
     * @return NcGlskDocument instance
     */
    public static NcGlskDocument importGlsk(InputStream zipInputStream) {
        try {
            // Load ZIP contents into TripleStore
            Map<String, Set<String>> keywordMap = new HashMap<>();
            TripleStore tripleStore = loadZipToTripleStore(zipInputStream, keywordMap);

            // Parse NC Profiles and build GLSK structure
            NcGlskDatasetParser parser = new NcGlskDatasetParser(tripleStore, keywordMap);
            Map<String, List<GlskPoint>> pointsByZone = parser.parse();

            return new NcGlskDocument(pointsByZone, parser.getValidityStart(), parser.getValidityEnd());

        } catch (IOException e) {
            throw new GlskException("Failed to import NC GLSK document from ZIP", e);
        }
    }

    /**
     * Load ZIP file contents into TripleStore.
     *
     * @param zipInputStream Input stream of ZIP file
     * @param keywordMap     filled with the contexts (one per file) of each profile keyword found in the headers
     * @return TripleStore with loaded RDF data
     * @throws IOException if ZIP reading fails
     */
    private static TripleStore loadZipToTripleStore(InputStream zipInputStream, Map<String, Set<String>> keywordMap) throws IOException {
        TripleStore tripleStore = TripleStoreFactory.create(NcConstants.TRIPLESTORE_RDF4J_NAME);

        int maxNbEntries = 200;
        int maxSizeEntry = 1_000_000_000;
        int countEntries = 0;

        try (ZipInputStream zis = new ZipInputStream(zipInputStream)) {
            ZipEntry zipEntry;
            while ((zipEntry = zis.getNextEntry()) != null && countEntries < maxNbEntries) {
                countEntries++;
                if (!zipEntry.isDirectory()) {
                    // The name of the entry comes from the archive: it is never used to name the context of the file, as it
                    // would end up in the queries (GRAPH <...>) and in the IRIs of the store.
                    String context = String.format(CONTEXT_NAME_FORMAT, countEntries);
                    loadZipEntry(zis, maxSizeEntry, context, keywordMap, tripleStore);
                }
            }
        }

        return tripleStore;
    }

    /**
     * Load individual ZIP entry into TripleStore. The keyword of the profile is read in its header, and the context of the
     * file (the name under which its triples are stored) is registered for this keyword.
     *
     * @param context name of the context of the file: it ends with {@code .xml}, as the triple store guesses the format of the
     *                RDF from it
     */
    private static void loadZipEntry(ZipInputStream zipInputStream,
                                     int maxSizeEntry,
                                     String context,
                                     Map<String, Set<String>> keywordMap,
                                     TripleStore tripleStore) throws IOException {
        int currentSizeEntry = 0;
        ByteArrayOutputStream header = new ByteArrayOutputStream();

        try (TemporaryFile temporaryFile = new TemporaryFile(createTempFile())) {
            File tempFile = temporaryFile.file();
            // Write ZIP entry to temporary file
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tempFile))) {
                InputStream in = new BufferedInputStream(zipInputStream);
                byte[] buffer = new byte[2048];
                int nBytes;

                while ((nBytes = in.read(buffer)) > 0 && currentSizeEntry < maxSizeEntry) {
                    out.write(buffer, 0, nBytes);
                    if (header.size() < NcGlskDocumentImporter.HEADER_SIZE) {
                        header.write(buffer, 0, Math.min(nBytes, NcGlskDocumentImporter.HEADER_SIZE - header.size()));
                    }
                    currentSizeEntry += nBytes;
                }
            }

            // The keyword is in the header of the profile, which is read as a whole (it may span several buffers)
            Matcher matcher = NcGlskDocumentImporter.KEYWORD.matcher(header.toString(StandardCharsets.UTF_8));
            if (matcher.find()) {
                keywordMap.computeIfAbsent(matcher.group(1).trim(), keyword -> new HashSet<>())
                          .add("contexts:" + context);
            }

            // Read RDF from temporary file into TripleStore
            try (FileInputStream fileInputStream = new FileInputStream(tempFile)) {
                // All the entries are read with the same base URL, so that an association of a profile (rdf:resource) to an object
                // declared in another one (rdf:ID) is resolved: it is what links the bids of the SIS profile to the RA of the RA profile
                tripleStore.read(fileInputStream, NcConstants.RDF_BASE_URL, context);
            }
        }
    }

    /**
     * Temporary file that is deleted when it is closed.
     */
    private record TemporaryFile(File file) implements AutoCloseable {
        @Override
        public void close() {
            try {
                Files.delete(file.toPath());
            } catch (IOException e) {
                file.deleteOnExit();
            }
        }
    }

    /**
     * Create temporary file (OS-specific permissions)
     */
    private static File createTempFile() throws IOException {
        if (SystemUtils.IS_OS_UNIX) {
            FileAttribute<Set<PosixFilePermission>> attr =
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
            return Files.createTempFile("ncGlsk", ".tmp", attr).toFile(); // Compliant
        } else {
            File tempFile = Files.createTempFile("ncGlsk", ".tmp").toFile(); //NOSONAR
            //sonar wants us to set readable and writable right after creating file
            //but it counts it as a bug if you don't use the return variable
            //and doesn't see the calls if you use the return variable...
            boolean tempFileOk = tempFile.setReadable(true, true) &&
                    tempFile.setWritable(true, true) &&
                    tempFile.setExecutable(true, true);
            if (!tempFileOk) {
                LOGGER.warn("Failed to set permissions on temporary file: {}", tempFile.getAbsolutePath());
            }
            return tempFile;
        }
    }

    @Override
    public List<String> getZones() {
        return new ArrayList<>(glskPointsByZone.keySet());
    }

    @Override
    public List<GlskPoint> getGlskPoints(String zone) {
        return glskPointsByZone.getOrDefault(zone, Collections.emptyList());
    }

    @Override
    public ZonalData<Scalable> getZonalScalable(Network network) {
        return new ZonalDataFromGlskDocument<>(this, network, NcGlskDocument::toScalable);
    }

    @Override
    public ZonalData<Scalable> getZonalScalable(Network network, Instant instant) {
        warnAboutZonesWithoutGlskAt(instant);
        return new ZonalDataFromGlskDocument<>(this, network, NcGlskDocument::toScalable, instant);
    }

    /**
     * Reports the zones that have a GLSK in the document but none at an instant. With the interpolation none, a bid only has
     * a value at the exact time of its time points, so an instant that is not one of them gets no GLSK for its zone, which
     * would otherwise go unnoticed.
     */
    private void warnAboutZonesWithoutGlskAt(Instant instant) {
        glskPointsByZone.forEach((zone, points) -> {
            if (!points.isEmpty() && points.stream().noneMatch(point -> point.containsInstant(instant))) {
                LOGGER.warn("Zone {} has GLSK points, but none of them applies at {}: the zone has no GLSK at this instant", zone, instant);
            }
        });
    }

    @Override
    public ZonalDataChronology<Scalable> getZonalScalableChronology(Network network) {
        return new ZonalDataChronologyFromGlskDocument<>(this, network, NcGlskDocument::toScalable);
    }

    /**
     * Converts a GLSK point to a scalable. The resources of a merit order are first resolved against the network, as the
     * generating units of the SIS profile are not necessarily the ids of the network elements. If none of them can be
     * resolved, there is nothing to scale: the scalable is empty.
     */
    private static Scalable toScalable(Network network, GlskPoint glskPoint) {
        return NcGlskResourceResolver.resolve(network, glskPoint)
                .map(resolvedPoint -> GlskPointScalableConverter.convert(network, resolvedPoint))
                .orElseGet(() -> {
                    LOGGER.warn("No resource of the merit order of zone {} could be found in the network: there is nothing to scale",
                            glskPoint.getSubjectDomainmRID());
                    Scalable[] noScalable = {};
                    return Scalable.upDown(Scalable.stack(noScalable), Scalable.stack(noScalable));
                });
    }

    /**
     * @return Document validity start instant: the earliest start of the profiles, empty if no profile declares a validity window
     */
    public Optional<Instant> getInstantStart() {
        return Optional.ofNullable(instantStart);
    }

    /**
     * @return Document validity end instant: the latest end of the profiles, empty if no profile declares a validity window
     */
    public Optional<Instant> getInstantEnd() {
        return Optional.ofNullable(instantEnd);
    }
}
