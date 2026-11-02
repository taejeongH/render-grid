package io.rendergrid.worker;

import java.io.IOException;

final class InvalidProjectException extends IOException {
    InvalidProjectException(String message) { super(message); }
}
