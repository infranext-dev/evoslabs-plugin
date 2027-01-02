package com.evoslabs.plugin.enforce;

/** Typed operations accepted by the enforcement gate. */
public sealed interface Operation permits Operation.FileRead, Operation.FileWrite, Operation.FileDelete,
        Operation.JarWrite, Operation.JarDelete, Operation.Command, Operation.Privilege, Operation.Restart,
        Operation.SecretSet {

    OperationType type();

    String path();

    record FileRead(String path) implements Operation {
        @Override
        public OperationType type() {
            return OperationType.FILE_READ;
        }
    }

    record FileWrite(String path) implements Operation {
        @Override
        public OperationType type() {
            return OperationType.FILE_WRITE;
        }
    }

    record FileDelete(String path) implements Operation {
        @Override
        public OperationType type() {
            return OperationType.FILE_DELETE;
        }
    }

    /** Jar write from the marketplace or a deploy build. */
    record JarWrite(OperationType type, String path) implements Operation {
        public JarWrite {
            if (type != OperationType.JAR_WRITE_MARKETPLACE && type != OperationType.JAR_WRITE_DEPLOY) {
                throw new IllegalArgumentException("jar writes require a marketplace or deploy operation type");
            }
        }
    }

    record JarDelete(String path) implements Operation {
        @Override
        public OperationType type() {
            return OperationType.JAR_DELETE;
        }
    }

    record Command(String command) implements Operation {
        @Override
        public OperationType type() {
            return OperationType.COMMAND;
        }

        @Override
        public String path() {
            return null;
        }
    }

    record Privilege(String action) implements Operation {
        @Override
        public OperationType type() {
            return OperationType.PRIVILEGE;
        }

        @Override
        public String path() {
            return null;
        }
    }

    record Restart() implements Operation {
        @Override
        public OperationType type() {
            return OperationType.RESTART;
        }

        @Override
        public String path() {
            return null;
        }
    }

    /** Secure secret entry: a typed operation, never free-form chat or file text. */
    record SecretSet(String key, String value) implements Operation {
        @Override
        public OperationType type() {
            return OperationType.SECRET_SET;
        }

        @Override
        public String path() {
            return null;
        }

        @Override
        public String toString() {
            return "SecretSet[key=" + key + ", value=REDACTED]";
        }
    }
}
