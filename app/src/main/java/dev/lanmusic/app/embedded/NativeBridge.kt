package dev.lanmusic.app.embedded

/** Must only be referenced after the service has checked ABI and page size. */
internal object NativeBridge {
    init {
        System.loadLibrary("c++_shared")
        System.loadLibrary("node")
        System.loadLibrary("kugou_server")
    }

    // Native constructs exactly: node, root/embedded-entry.js, socketPath, secret.
    external fun start(root: String, socketPath: String, port: Int, secret: String): Int
}
