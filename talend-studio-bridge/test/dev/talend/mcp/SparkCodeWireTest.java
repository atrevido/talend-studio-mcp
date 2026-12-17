package dev.talend.mcp;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Boundary includes the command prefix, the serialized JSON wrapper and the terminating LF. */
public final class SparkCodeWireTest {
    private static final String REQUEST = """
        {"project":"TEST","item":"_job","ops":[{"op":"setSparkJavaCode","expectedVersion":"0.1","updates":[{"node":"tJava_1","code":"%s"}]}]}""";

    private static int bytes(String json) {
        return ("editJobGraph " + json + "\n").getBytes(StandardCharsets.UTF_8).length;
    }

    private static void tooLarge(String json) {
        try {
            EditJobGraph.parse(json);
            throw new AssertionError("oversized request accepted");
        } catch (IllegalArgumentException ex) {
            if (!"edit-job request is too large".equals(ex.getMessage())) throw ex;
        }
    }

    private static String read(String frame) throws IOException {
        return McpActivator.readCommand(new ByteArrayInputStream(frame.getBytes(StandardCharsets.UTF_8)));
    }

    private static void rejectFrame(String frame) throws IOException {
        try {
            read(frame);
            throw new AssertionError("invalid wire frame accepted");
        } catch (IllegalArgumentException expected) {
            // Rejected before dispatch.
        }
    }

    public static void main(String[] args) throws IOException {
        String apply = REQUEST.replace("\"ops\":", "\"dryRun\":false,\"confirm\":true,\"expectedRevision\":\""
            + "a".repeat(64) + "\",\"ops\":");
        for (String template : new String[] { REQUEST, apply }) {
            String code = "я".repeat(27000) + "\\n";
            String exact = code + "x".repeat(131072 - bytes(template.formatted(code)));
            String command = "editJobGraph " + template.formatted(exact);
            if (!command.equals(read(command + "\n"))) throw new AssertionError("frame changed");
            rejectFrame(" " + command + "\n");
            rejectFrame(command + " \n");
            rejectFrame(command + "\r\n");
            rejectFrame(command);
            if (!"editJobGraph {}".equals(read(" editJobGraph {}\r\n"))) throw new AssertionError();
            var request = EditJobGraph.parse(template.formatted(exact));
            if (!request.sparkBatch() || request.dryRun() != template.equals(REQUEST)) throw new AssertionError();
            tooLarge(template.formatted(exact + "x"));
            tooLarge(template.formatted("я".repeat(65536)));
        }
        tooLarge(REQUEST.formatted("x".repeat(32001)).replace("setSparkJavaCode", "replaceSparkJoblet"));
        for (String invalid : new String[] { "\"PRIVATE_MARKER\"",
                REQUEST.formatted("ok").replace("]}]}", "]},\"PRIVATE_MARKER\"]}"),
                "{\"project\":\"TEST\",\"item\":\"_job\",\"ops\":\"PRIVATE_MARKER\"}" }) {
            try {
                EditJobGraph.parse(invalid);
                throw new AssertionError("invalid graph payload accepted");
            } catch (IllegalArgumentException ex) {
                if (ex.getMessage().contains("PRIVATE_MARKER")) throw new AssertionError("request content leaked");
            }
        }
        if (read("apply " + "x".repeat(140000) + "\n").length() != 140006) throw new AssertionError();
        System.out.println("PASS: CODE preview/apply UTF-8 wire boundary, legacy cap unchanged");
    }
}
