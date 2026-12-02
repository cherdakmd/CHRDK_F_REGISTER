package ru.cherdakmd.chrdkweb.setup;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Offline console interface. This tool does not install anything or connect to a server. */
public final class ConsoleCredentialSetup {
    private static final String DEFAULT_HOST="web-api.chrdk.space";
    private ConsoleCredentialSetup() { }

    public static void main(String[] args) {
        int result;
        try {
            if (args.length!=0) throw new IllegalArgumentException("No arguments accepted");
            result=run(new InputStreamReader(System.in,StandardCharsets.UTF_8),
                    new OutputStreamWriter(System.out,StandardCharsets.UTF_8),
                    Path.of(System.getProperty("chrdk.setup.parent",".")));
        } catch (Exception error) {
            System.out.println("Не удалось запустить программу. Проверьте, что архив полностью распакован.");
            result=1;
        }
        if (result!=0) System.exit(result);
    }

    static int run(Reader input,Writer output,Path parent) throws Exception {
        var in=new BufferedReader(input); var out=new PrintWriter(output,true);
        out.println("============================================================");
        out.println("                ЧЕРДАК  /  СЕРТИФИКАТЫ САЙТА");
        out.println("============================================================");
        out.println("Создаём уникальные ключи на этом компьютере, без интернета.");
        out.println("Их нельзя отправлять в чат или публиковать в интернете.");
        out.println();
        out.println("Домен игрового API. Нажмите Enter для web-api.chrdk.space:");
        out.print("> "); out.flush();
        String entered=in.readLine();
        if (entered==null) { out.println("Ввод прерван. Файлы не создавались."); return 1; }
        String host=entered.trim().isEmpty() ? DEFAULT_HOST : entered.trim();
        // Validate before creating a result folder; no domain or path from a website.
        if (!host.equals(host.toLowerCase(java.util.Locale.ROOT)) || host.length()>253
                || !host.matches("(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
                || host.matches("[0-9.]+")) {
            out.println("ОШИБКА: введите домен без https://, порта и пробелов. Файлы не создавались."); return 1;
        }
        if (parent==null || !Files.isDirectory(parent,LinkOption.NOFOLLOW_LINKS)) {
            out.println("ОШИБКА: папка программы недоступна. Полностью распакуйте архив и запустите заново."); return 1;
        }
        Path resultParent;
        try { resultParent=Files.createTempDirectory(parent.toAbsolutePath().normalize(),"CHRDK-keys-"); }
        catch (Exception error) {
            out.println("ОШИБКА: не удалось создать папку рядом с программой. Проверьте права записи."); return 1;
        }
        out.println(); out.println("Генерация началась. Не закрывайте окно; это может занять до двух минут.");
        var stage=new AtomicReference<>("подготовка");
        var timer=Executors.newSingleThreadScheduledExecutor(r -> { var t=new Thread(r,"chrdk-setup-progress"); t.setDaemon(true); return t; });
        timer.scheduleAtFixedRate(() -> { out.println("  ... работаем: "+stage.get()); out.flush(); },10,10,TimeUnit.SECONDS);
        try {
            Path result=WebCredentialSetup.generate(resultParent,host,step -> {
                switch(step) {
                    case "server" -> { stage.set("создаём сертификат сервера"); out.println("[1/4] Создаём сертификат сервера..."); }
                    case "client" -> { stage.set("создаём ключ сайта"); out.println("[2/4] Создаём сертификат и ключ сайта..."); }
                    case "verify" -> { stage.set("проверяем ключи"); out.println("[3/4] Проверяем созданные ключи..."); }
                    case "write" -> { stage.set("сохраняем файлы"); out.println("[4/4] Сохраняем файлы..."); }
                    case "done" -> stage.set("завершено");
                    default -> throw new IllegalStateException("Unknown setup stage");
                }
                out.flush();
            });
            out.println(); out.println("ГОТОВО! Ключи созданы. Папка с результатом:");
            out.println(result); out.println();
            out.println("server          — файлы для игрового сервера");
            out.println("website-private — файлы для закрытой папки сайта");
            out.println("Не отправляйте файлы в чат и не публикуйте их.");
            out.println("На сервер пока ничего не загружено; вернитесь к инструкции пункта 1.");
            return 0;
        } catch (Exception error) {
            out.println(); out.println("ОШИБКА на этапе: "+stage.get());
            out.println("Тип ошибки: "+error.getClass().getSimpleName());
            if (error instanceof java.nio.file.AccessDeniedException || error instanceof java.nio.file.FileSystemException)
                out.println("Проверьте права на запись в папку программы и антивирус.");
            else if (error instanceof IllegalStateException)
                out.println("Не удалось создать или проверить сертификаты. Проверьте, что архив полностью распакован.");
            else out.println("Не удалось создать файлы. Проверьте доступ к папке программы и попробуйте снова.");
            out.println("Частичные файлы в папке ниже НЕ использовать:"); out.println(resultParent);
            out.println("Можете прислать скриншот этого окна, но не сами файлы и не их содержимое.");
            return 1;
        } finally { timer.shutdownNow(); }
    }
}
