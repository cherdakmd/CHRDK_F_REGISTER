package ru.cherdakmd.chrdkweb;

import java.awt.Desktop;
import java.net.URI;
import java.nio.file.Path;

/** Local, fictional-user demo; never deploy. */
public final class WindowsPreviewLauncher {
    public static void main(String[] args) throws Exception {
        var server = ForumDevServer.start("127.0.0.1", 4175, Path.of("data"), Path.of("site"));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { server.close(); } catch (Exception ignored) { }
        }));
        var address = URI.create("http://127.0.0.1:4175/");
        System.out.println("Fictional local demo only. Do not enter real passwords or personal data.");
        System.out.println("Open in browser: " + address);
        System.out.println("Leave this window open. Close it to stop the demo.");
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(address);
            }
        } catch (Exception ignored) {
            System.out.println("Browser did not open automatically; open the address above manually.");
        }
    }
}
