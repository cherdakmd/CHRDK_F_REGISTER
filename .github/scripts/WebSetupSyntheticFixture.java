// CI fixture only: creates fresh credentials in a disposable, synthetic server directory.
// Not part of either production JAR or the Windows GUI package.
import java.nio.file.Path;
import ru.cherdakmd.chrdkweb.setup.WebCredentialSetup;

public final class WebSetupSyntheticFixture {
    public static void main(String[] args) throws Exception {
        if (args.length!=2) throw new IllegalArgumentException("Expected fixture directory and host");
        WebCredentialSetup.generate(Path.of(args[0]),args[1]);
    }
}
