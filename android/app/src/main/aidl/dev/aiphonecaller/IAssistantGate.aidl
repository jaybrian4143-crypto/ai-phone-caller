package dev.aiphonecaller;

/** What the process that is reachable from the internet may ask of the main process. */
interface IAssistantGate {
    /** A request from outside and its answer, both as in tunnel/go/tunnel/carrier.go. */
    byte[] handle(in byte[] request);

    /** How far the tunnel is, see State in tunnel/go/tunnel/tunnel.go. */
    void onState(String state);
}
