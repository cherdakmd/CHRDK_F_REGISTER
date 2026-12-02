package ru.cherdakmd.chrdkweb.setup;

import java.awt.GraphicsEnvironment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import javax.swing.JFileChooser;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;

/**
 * Generates a unique private TLS identity on the operator's computer. No network,
 * no server credentials and no account data. This is NOT an installer: the public
 * login, private proxy and safe migration still need a completed deployment path.
 */
public final class WebCredentialSetup {
    private WebCredentialSetup() { }
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String OUTPUT = "CHRDK-web-credentials";
    private static final int VALIDITY_DAYS = 365;

    public static void main(String[] args) {
        if (args.length != 0 || GraphicsEnvironment.isHeadless()) {
            System.err.println("This tool requires a graphical desktop.");
            return;
        }
        SwingUtilities.invokeLater(WebCredentialSetup::showDialog);
    }
    private static void showDialog() {
        String domain=JOptionPane.showInputDialog(null,
                "Имя игрового API (например, web-api.chrdk.space):", "Подготовка сертификатов сайта", JOptionPane.QUESTION_MESSAGE);
        if (domain==null) return;
        final String host;
        try { host=validHost(domain); }
        catch (IllegalArgumentException bad) { JOptionPane.showMessageDialog(null,"Введите корректное имя домена без https:// и порта."); return; }
        JFileChooser chooser=new JFileChooser(); chooser.setDialogTitle("Выберите отдельную папку для защищённых файлов");
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (chooser.showSaveDialog(null)!=JFileChooser.APPROVE_OPTION) return;
        Path parent=chooser.getSelectedFile().toPath();
        JOptionPane.showMessageDialog(null,"Создание сертификатов может занять до минуты. Не закрывайте программу.");
        new SwingWorker<Path,Void>() {
            protected Path doInBackground() throws Exception { return generate(parent,host); }
            protected void done() {
                try {
                    Path result=get();
                    JOptionPane.showMessageDialog(null,"Файлы созданы в папке:\n"+result+"\n\nНе отправляйте папку в чат: в ней есть секретные ключи.\nЭто ещё не установка сайта.");
                } catch (Exception failure) {
                    JOptionPane.showMessageDialog(null,"Не удалось создать сертификаты. Проверьте права и убедитесь, что папка CHRDK-web-credentials ещё не существует.\nНе используйте частично созданные файлы.","Ошибка",JOptionPane.ERROR_MESSAGE);
                }
            }
        }.execute();
    }

    /** Generates into a new fixed directory; never overwrites or deletes operator files. */
    public static Path generate(Path parent,String host) throws Exception {
        return generate(parent,host,stage -> { });
    }
    /** Progress contains only fixed stage identifiers; never includes credentials. */
    static Path generate(Path parent,String host,java.util.function.Consumer<String> progress) throws Exception {
        java.util.Objects.requireNonNull(progress);
        host=validHost(host);
        if (parent==null || !Files.isDirectory(parent,LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Invalid output parent");
        Path out=parent.toAbsolutePath().normalize().resolve(OUTPUT);
        directory(out); Path server=out.resolve("server"), privateSite=out.resolve("website-private"), temp=out.resolve("temporary");
        directory(server); directory(privateSite); directory(temp);
        char[] serverPassword=randomPassword(), clientPassword=randomPassword();
        Path serverPasswordFile=temp.resolve("server-password.txt"), clientPasswordFile=temp.resolve("client-password.txt");
        Path serverStore=temp.resolve("server.p12"), clientStore=temp.resolve("client.p12");
        try {
            writeSecret(serverPasswordFile,new String(serverPassword)+'\n');
            writeSecret(clientPasswordFile,new String(clientPassword)+'\n');
            progress.accept("server");
            generateKey(serverStore,serverPasswordFile,"server", "CN="+host, "SAN=dns:"+host,"EKU=serverAuth");
            progress.accept("client");
            generateKey(clientStore,clientPasswordFile,"proxy", "CN=CHRDK Web Proxy", "EKU=clientAuth");
            progress.accept("verify");
            restrict(serverStore,false); restrict(clientStore,false);
            KeyStore serverKeys=load(serverStore,serverPassword), clientKeys=load(clientStore,clientPassword);
            var serverCert=(X509Certificate)serverKeys.getCertificate("server");
            var clientCert=(X509Certificate)clientKeys.getCertificate("proxy");
            if (serverCert==null || clientCert==null || clientKeys.getKey("proxy",clientPassword)==null) throw new IllegalStateException("Incomplete certificate");
            progress.accept("write");
            String serverPem=pem("CERTIFICATE",serverCert.getEncoded());
            writeSecret(privateSite.resolve("web-server-ca.pem"),serverPem);
            writeSecret(server.resolve("web-server-ca.pem"),serverPem);
            String proxyPem=pem("CERTIFICATE",clientCert.getEncoded());
            writeSecret(privateSite.resolve("proxy-client.pem"),proxyPem);
            writeSecret(server.resolve("web-proxy-client.pem"),proxyPem);
            byte[] key=clientKeys.getKey("proxy",clientPassword).getEncoded();
            if (key==null) throw new IllegalStateException("Private key unavailable");
            try { writeSecret(privateSite.resolve("proxy-client.key"),pem("PRIVATE KEY",key)); }
            finally { Arrays.fill(key,(byte)0); }
            // keytool receives ASCII relative paths in a private working directory;
            // this avoids Windows command-line encoding problems in Cyrillic folders.
            Files.move(serverStore,server.resolve("web-tls.p12"));
            Files.move(serverPasswordFile,server.resolve("web-tls-password.txt"));
            writeSecret(out.resolve("README.txt"),"СЕКРЕТНЫЕ ФАЙЛЫ. Не публикуйте и не отправляйте их другим людям.\n"
                    +"Сертификаты действуют один год. Данная утилита не устанавливает и не включает сайт.\n");
        } finally {
            Arrays.fill(serverPassword,'\0'); Arrays.fill(clientPassword,'\0');
            Files.deleteIfExists(clientStore); Files.deleteIfExists(clientPasswordFile);
            Files.deleteIfExists(serverStore); Files.deleteIfExists(serverPasswordFile); Files.deleteIfExists(temp);
        }
        progress.accept("done");
        return out;
    }
    private static void generateKey(Path store,Path password,String alias,String subject,String... extensions) throws Exception {
        String tool=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name","").toLowerCase(Locale.ROOT).contains("win") ? "keytool.exe" : "keytool").toString();
        var command=new java.util.ArrayList<String>(java.util.List.of(tool,"-genkeypair","-alias",alias,"-keyalg","RSA","-keysize","2048",
                "-validity",Integer.toString(VALIDITY_DAYS),"-dname",subject,"-storetype","PKCS12","-keystore",store.getFileName().toString(),
                "-storepass:file",password.getFileName().toString(),"-keypass:file",password.getFileName().toString(),"-noprompt"));
        for (String extension:extensions) { command.add("-ext"); command.add(extension); }
        if (!store.getParent().equals(password.getParent())) throw new IllegalArgumentException("Key and password must share a directory");
        Process process=new ProcessBuilder(command).directory(store.getParent().toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        if (!process.waitFor(60,TimeUnit.SECONDS)) { process.destroyForcibly(); process.waitFor(); throw new IllegalStateException("Certificate generation timed out"); }
        if (process.exitValue()!=0) throw new IllegalStateException("Certificate generation failed");
    }
    private static KeyStore load(Path file,char[] password) throws Exception {
        var keys=KeyStore.getInstance("PKCS12"); try (var input=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) { keys.load(input,password); } return keys;
    }
    private static String validHost(String value) {
        if (value==null || value.length()>253 || !value.equals(value.toLowerCase(Locale.ROOT))
                || !value.matches("(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
                || value.matches("[0-9.]+")) throw new IllegalArgumentException("Invalid API domain");
        return value;
    }
    private static char[] randomPassword() { byte[] bytes=new byte[32]; RANDOM.nextBytes(bytes); try { return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).toCharArray(); } finally { Arrays.fill(bytes,(byte)0); } }
    private static String pem(String label,byte[] data) { return "-----BEGIN "+label+"-----\n"+Base64.getMimeEncoder(64,new byte[]{'\n'}).encodeToString(data)+"\n-----END "+label+"-----\n"; }
    private static void directory(Path path) throws Exception {
        try { Files.createDirectory(path,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))); }
        catch (UnsupportedOperationException unsupported) { Files.createDirectory(path); }
    }
    private static void restrict(Path path,boolean directory) throws Exception {
        try { Files.setPosixFilePermissions(path,PosixFilePermissions.fromString(directory?"rwx------":"rw-------")); }
        catch (UnsupportedOperationException ignored) { /* On Windows the output inherits the chosen folder's ACL. */ }
    }
    private static void writeSecret(Path path,String value) throws Exception {
        try { Files.createFile(path,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))); }
        catch (UnsupportedOperationException unsupported) { Files.createFile(path); }
        Files.writeString(path,value,StandardCharsets.UTF_8);
    }
}
