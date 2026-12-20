package com.admin.service.impl;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TunnelServiceImplPortSelectionTest {

    @Test
    void skipsPortAlreadyHeldByAReportedNodeService() {
        List<Integer> candidates = TunnelServiceImpl.parsePorts("13921-13926");

        List<Integer> available = TunnelServiceImpl.filterAvailablePorts(candidates, Set.of(13921));

        assertEquals(List.of(13922, 13923, 13924, 13925, 13926), available);
    }
}
