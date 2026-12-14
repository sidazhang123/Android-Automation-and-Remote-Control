package dev.lowlatency.remote.control;

public final class ShutdownRequestTest {
    private static void rejected(ShutdownRequest request, Object id, boolean active, ShutdownRequest.Action action) {
        try {
            request.submit(id, active, action);
            throw new AssertionError("Expected rejection");
        } catch (Exception expected) { }
    }

    public static void main(String[] args) throws Exception {
        int[] calls = {0};
        ShutdownRequest.Action accepted = () -> { calls[0]++; return true; };
        ShutdownRequest first = new ShutdownRequest();
        rejected(first, null, true, accepted);
        rejected(first, 42, true, accepted);
        rejected(first, "bad id", true, accepted);
        rejected(first, "request-1", false, accepted);
        rejected(first, "request-1", true, null);
        if (calls[0] != 0) throw new AssertionError("Invalid or stale request reached actuator");
        first.submit("request-1", true, accepted);
        rejected(first, "request-1", true, accepted);
        rejected(first, "request-2", true, accepted);
        if (calls[0] != 1) throw new AssertionError("Duplicate reached actuator");

        ShutdownRequest refused = new ShutdownRequest();
        rejected(refused, "request-2", true, () -> { calls[0]++; return false; });
        rejected(refused, "request-3", true, accepted);

        ShutdownRequest unknown = new ShutdownRequest();
        rejected(unknown, "request-4", true, () -> { calls[0]++; throw new Exception("Binder disconnected"); });
        rejected(unknown, "request-5", true, accepted);
        if (calls[0] != 3) throw new AssertionError("Repeated attempted device shutdown");
        System.out.println("Shutdown request checks passed using a fake actuator");
    }
}
