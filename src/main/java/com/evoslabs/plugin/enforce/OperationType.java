package com.evoslabs.plugin.enforce;

/** Typed plugin operations recognized by the enforcement gate. */
public enum OperationType {
    FILE_READ,
    FILE_WRITE,
    FILE_DELETE,
    JAR_WRITE_MARKETPLACE,
    JAR_WRITE_DEPLOY,
    JAR_DELETE,
    COMMAND,
    PRIVILEGE,
    RESTART,
    SECRET_SET;

    public boolean isJarWrite() {
        return this == JAR_WRITE_MARKETPLACE || this == JAR_WRITE_DEPLOY;
    }
}
