package cn.agentplatform.standalone;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

final class LocalSecret {
    private LocalSecret() {}

    static boolean reference(String value) {
        return value.matches("env:[A-Za-z_][A-Za-z0-9_]{0,127}") || value.startsWith("file:") && value.length() > 5;
    }

    static String read(String reference, Path directory, String errorCode) {
        String value = readMaterial(reference, directory, errorCode);
        if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) throw unavailable(errorCode);
        return value;
    }

    static String readMaterial(String reference, Path directory, String errorCode) {
        if (!reference(reference)) throw unavailable(errorCode);
        String value;
        if (reference.startsWith("env:")) {
            value = System.getenv(reference.substring(4));
        } else {
            var file = directory.resolve(reference.substring(5)).normalize();
            try (var input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
                byte[] bytes = input.readNBytes(8193);
                if (bytes.length > 8192) throw unavailable(errorCode);
                value = new String(bytes, StandardCharsets.UTF_8).strip();
            } catch (IOException inaccessible) {
                throw unavailable(errorCode);
            }
        }
        if (value == null || value.isBlank() || value.length() > 8192) {
            throw unavailable(errorCode);
        }
        return value;
    }

    private static InstallRejected unavailable(String code) {
        return new InstallRejected(code, "The deployed secret reference is unavailable");
    }
}
