package dev.openhusky.core.runtime;

enum Phase implements Route { PROCESS_INPUT, CALL_MODEL, EXECUTE_TOOLS, ROUTE_AFTER_TOOLS }
