plugins {
    `java-library`
}

// Pure Java: no Spring, no I/O frameworks. Shared by the proxy and the offline tools
// so the simulator and the live system run the same policy and feature code.
