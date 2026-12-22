/*
 * Copyright 2026 OpenAIRE AMKE & Athena Research and Innovation Center
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package gr.uoa.di.madgik.node.service;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import gr.uoa.di.madgik.node.exception.InvalidCapabilitiesException;
import gr.uoa.di.madgik.node.exception.ReadCapabilitiesException;
import gr.uoa.di.madgik.node.exception.WriteCapabilitiesException;
import gr.uoa.di.madgik.node.capabilities.model.Capability;
import gr.uoa.di.madgik.node.capabilities.model.NodeCapabilities;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class FileBackedEndpointService implements EndpointService {

    private static final Logger logger = LoggerFactory.getLogger(FileBackedEndpointService.class);
    private final Path capabilitiesPath;
    private final Duration cacheTtl;
    private final Clock clock;
    private final ObjectMapper objectMapper;

    private NodeCapabilities cachedCapabilities;
    private Instant cachedAt;

    @Autowired
    public FileBackedEndpointService(
            @Value("${capabilities.filepath}") String capabilitiesPath,
            @Value("${capabilities.cache.ttl:PT60S}") Duration cacheTtl,
            ObjectMapper objectMapper) {
        this(capabilitiesPath, cacheTtl, objectMapper, Clock.systemUTC());
    }

    public FileBackedEndpointService(String capabilitiesPath, ObjectMapper objectMapper) {
        this(capabilitiesPath, Duration.ofSeconds(60), objectMapper, Clock.systemUTC());
    }

    FileBackedEndpointService(String capabilitiesPath, Duration cacheTtl, ObjectMapper objectMapper, Clock clock) {
        this.capabilitiesPath = Path.of(capabilitiesPath);
        this.cacheTtl = cacheTtl;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public synchronized NodeCapabilities get() {
        if (cachedCapabilities == null || cacheExpired()) {
            cachedCapabilities = readFile();
            cachedAt = clock.instant();
        }
        return cachedCapabilities;
    }

    public synchronized NodeCapabilities update(NodeCapabilities capabilities) {
        rejectBlank(capabilities.getNodeEndpoint(), "node_endpoint");
        validateFields(capabilities);
        assignMissingIds(capabilities);
        validateUniqueIds(capabilities);
        validateUnchangedTypes(capabilities);
        NodeCapabilities writtenCapabilities = writeFile(capabilities);
        cachedCapabilities = writtenCapabilities;
        cachedAt = clock.instant();
        return writtenCapabilities;
    }

    /**
     * Persists derived ids for stored capabilities that have none. Failures are logged and never abort
     * startup; affected capabilities are served without ids until the next successful update.
     */
    @EventListener(ApplicationReadyEvent.class)
    public synchronized void fillMissingIds() {
        if (Files.notExists(capabilitiesPath)) {
            return;
        }

        try {
            NodeCapabilities read = readFile();
            int assigned = assignMissingIds(read);
            if (assigned > 0) {
                writeFile(read);
                logger.info("Assigned ids to {} stored capabilities", assigned);
            }
            cachedCapabilities = read;
            cachedAt = clock.instant();
        } catch (ReadCapabilitiesException | WriteCapabilitiesException e) {
            logger.warn("Could not assign missing capability ids in {}", capabilitiesPath, e);
        }
    }

    private int assignMissingIds(NodeCapabilities capabilities) {
        if (capabilities.getCapabilities() == null) {
            return 0;
        }

        int assigned = 0;
        for (Capability capability : capabilities.getCapabilities()) {
            if (capability != null && capability.getId() == null) {
                capability.setId(Capability.deriveId(capability.getCapabilityType(), capability.getEndpoint()));
                if (capability.getId() != null) {
                    assigned++;
                }
            }
        }
        return assigned;
    }

    private void validateFields(NodeCapabilities capabilities) {
        if (capabilities.getCapabilities() == null) {
            return;
        }

        List<Capability> entries = capabilities.getCapabilities();
        Set<String> types = new HashSet<>();
        for (int i = 0; i < entries.size(); i++) {
            Capability capability = entries.get(i);
            if (capability == null) {
                continue;
            }
            if (capability.getCapabilityType() == null || capability.getCapabilityType().isBlank()) {
                throw new InvalidCapabilitiesException("capabilities[" + i + "].capability_type is required");
            }
            if (capability.getEndpoint() == null || capability.getEndpoint().toString().isBlank()) {
                throw new InvalidCapabilitiesException("capabilities[" + i + "].endpoint is required");
            }

            String prefix = "capabilities[" + i + "].";
            String type = capability.getCapabilityType().trim();
            if (!types.add(type.toLowerCase(Locale.ROOT))) {
                throw new InvalidCapabilitiesException(prefix + "capability_type repeats an earlier entry: " + type);
            }

            rejectBlank(capability.getVersion(), prefix + "version");
            rejectBlank(capability.getApiSpec(), prefix + "api_spec");
            rejectBlank(capability.getProtocol(), prefix + "protocol");
            rejectBlank(capability.getStatus(), prefix + "status");
        }
    }

    private void rejectBlank(Object value, String field) {
        if (value != null && value.toString().isBlank()) {
            throw new InvalidCapabilitiesException(field + " must not be empty; use null or omit it");
        }
    }

    private void validateUniqueIds(NodeCapabilities capabilities) {
        if (capabilities.getCapabilities() == null) {
            return;
        }

        Set<UUID> seen = new HashSet<>();
        for (Capability capability : capabilities.getCapabilities()) {
            if (capability != null && capability.getId() != null && !seen.add(capability.getId())) {
                throw new InvalidCapabilitiesException("Duplicate capability id: " + capability.getId());
            }
        }
    }

    /** An id keeps referring to the same kind of capability for as long as it is stored. */
    private void validateUnchangedTypes(NodeCapabilities capabilities) {
        if (capabilities.getCapabilities() == null) {
            return;
        }

        Map<UUID, String> storedTypes = storedTypesById();
        List<Capability> entries = capabilities.getCapabilities();
        for (int i = 0; i < entries.size(); i++) {
            Capability capability = entries.get(i);
            if (capability == null) {
                continue;
            }
            String storedType = storedTypes.get(capability.getId());
            if (storedType != null && !storedType.trim().equalsIgnoreCase(capability.getCapabilityType().trim())) {
                throw new InvalidCapabilitiesException("capabilities[" + i + "].capability_type cannot change from "
                        + storedType.trim() + " for an existing id; remove the capability and add a new one");
            }
        }
    }

    private Map<UUID, String> storedTypesById() {
        NodeCapabilities stored;
        try {
            stored = readFile();
        } catch (ReadCapabilitiesException e) {
            // An update must still be able to replace an unreadable file.
            logger.warn("Could not compare the update with the stored capabilities", e);
            return Map.of();
        }

        Map<UUID, String> types = new HashMap<>();
        if (stored.getCapabilities() == null) {
            return types;
        }
        for (Capability capability : stored.getCapabilities()) {
            if (capability == null || capability.getCapabilityType() == null) {
                continue;
            }
            UUID id = capability.getId() != null
                    ? capability.getId()
                    : Capability.deriveId(capability.getCapabilityType(), capability.getEndpoint());
            if (id != null) {
                types.put(id, capability.getCapabilityType());
            }
        }
        return types;
    }

    private boolean cacheExpired() {
        return cachedAt == null || !clock.instant().isBefore(cachedAt.plus(cacheTtl));
    }

    private NodeCapabilities readFile() {
        // A missing file is expected on first startup before any capabilities have been registered.
        if (Files.notExists(capabilitiesPath)) {
            logger.info("Capabilities file does not exist yet at {}", capabilitiesPath);
            return new NodeCapabilities();
        }

        try {
            return objectMapper.readValue(capabilitiesPath.toFile(), NodeCapabilities.class);
        } catch (JacksonException e) {
            throw new ReadCapabilitiesException("Could not read capabilities file: " + capabilitiesPath, e);
        }
    }

    private NodeCapabilities writeFile(NodeCapabilities capabilities) {
        Path tempFile = null;

        try {
            tempFile = createTempFileInTargetDirectory();

            try (OutputStream stream = Files.newOutputStream(tempFile)) {
                objectMapper.writerWithDefaultPrettyPrinter().writeValue(stream, capabilities);
            }

            moveIntoPlace(tempFile, capabilitiesPath);
            logger.info("Successfully wrote capabilities file to {}", capabilitiesPath);
            return capabilities;
        } catch (IOException e) {
            throw new WriteCapabilitiesException("Could not write capabilities file: " + capabilitiesPath, e);
        } finally {
            deleteTempFile(tempFile);
        }
    }

    private Path createTempFileInTargetDirectory() throws IOException {
        Path targetDirectory = capabilitiesPath.toAbsolutePath().getParent();

        if (targetDirectory == null) {
            return Files.createTempFile("capabilities-", ".json");
        }

        Files.createDirectories(targetDirectory);
        return Files.createTempFile(targetDirectory, "capabilities-", ".json");
    }

    private void moveIntoPlace(Path source, Path target) throws IOException {
        try {
            // Replace the target only after the full JSON payload has been written successfully.
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            // Fall back to a regular replace on filesystems that do not support atomic moves.
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void deleteTempFile(Path tempFile) {
        if (tempFile == null) {
            return;
        }

        try {
            Files.deleteIfExists(tempFile);
        } catch (IOException e) {
            logger.warn("Could not delete temporary capabilities file {}", tempFile, e);
        }
    }
}
