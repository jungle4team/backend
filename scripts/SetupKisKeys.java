import java.io.IOException;
import java.io.StringReader;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.*;
import java.util.regex.Pattern;

/** 개인 로컬 DB 전용. backend에서 java scripts/SetupKisKeys.java 실행. */
class SetupKisKeys {
    private static final String NAME = "KIS_KEYS_FILE";
    private static final Pattern SETTING = Pattern.compile(
            "(?m)^[ \\t]*(?:KIS_KEYS_FILE|kis\\.keys-file)(?=[ \\t:=]|$).*");

    public static void main(String[] args) {
        try {
            Path script = Path.of(System.getProperty("jdk.launcher.sourcefile")).toRealPath();
            setup(script.getParent().getParent());
        } catch (IllegalStateException e) {
            System.err.println(e.getMessage());
            System.exit(1);
        } catch (Exception e) {
            System.err.println("설정 실패. .env와 키 파일의 형식 및 접근 권한을 확인하세요.");
            System.exit(1);
        }
    }

    static void setup(Path backend) throws Exception {
        Path env = backend.resolve(".env");
        if (Files.isSymbolicLink(env)) throw new IllegalStateException(".env 심볼릭 링크는 직접 설정하세요.");
        boolean exists = Files.exists(env);
        String original = exists ? Files.readString(env) : "";
        String text = original.startsWith("\uFEFF") ? original.substring(1) : original;
        var setting = SETTING.matcher(text);
        boolean found = setting.find();
        int start = found ? setting.start() : -1;
        int end = found ? setting.end() : -1;
        if (found && setting.find()) throw new IllegalStateException(".env에 키 경로가 중복됩니다. 하나만 남겨 주세요.");

        var props = new Properties();
        props.load(new StringReader(text));
        String configured = props.getProperty(NAME, props.getProperty("kis.keys-file", "")).strip();
        boolean hasPath = !configured.isEmpty();
        String override = System.getenv(NAME);
        if (override != null && !override.isBlank()) {
            if (!configured.isEmpty() && !Path.of(override).equals(Path.of(configured))) {
                throw new IllegalStateException("OS의 KIS_KEYS_FILE과 .env 경로가 다릅니다. 먼저 확인하세요.");
            }
            configured = override;
        }
        Path key = configured.isEmpty() ? Path.of(System.getProperty("user.home"), "stock-kis-keys.properties")
                : Path.of(configured);
        if (!key.isAbsolute() || key.normalize().startsWith(backend) || Files.isSymbolicLink(key)) {
            throw new IllegalStateException("저장소 밖의 키 파일 절대 경로를 사용하세요.");
        }
        if (Files.notExists(key)) {
            if (!configured.isEmpty()) {
                throw new IllegalStateException("설정된 키 파일이 없습니다. 기존 키 파일을 복구하거나 경로를 확인하세요.");
            }
            createKeys(key);
            System.out.println("개인용 암호화 키와 중복 확인 키를 생성했습니다.");
        }
        validateKeys(key);
        if (hasPath) {
            System.out.println("기존 키와 .env 설정을 유지했습니다.");
            return;
        }

        String line = NAME + "=" + key.toString().replace(java.io.File.separatorChar, '/');
        String nl = text.contains("\r\n") ? "\r\n" : text.contains("\n") ? "\n" : System.lineSeparator();
        String result = found ? text.substring(0, start) + line + text.substring(end)
                : text + (text.isEmpty() || text.endsWith("\n") ? "" : nl) + line + nl;
        if (exists && !Files.readString(env).equals(original)) {
            throw new IllegalStateException("실행 중 .env가 변경됐습니다. 다시 실행하세요.");
        }
        Files.writeString(env, result, exists ? StandardOpenOption.TRUNCATE_EXISTING : StandardOpenOption.CREATE_NEW);
        System.out.println("backend/.env에 KIS_KEYS_FILE을 설정했습니다. 키 파일은 백업하고 Git에 올리지 마세요.");
    }

    private static void createKeys(Path key) throws Exception {
        if (java.io.File.separatorChar == '/') {
            Files.createFile(key, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } else {
            // 빈 파일의 상속 권한을 제거한 뒤에만 키를 기록한다.
            Files.createFile(key);
            String icacls = Path.of(System.getenv("SystemRoot"), "System32", "icacls.exe").toString();
            var owner = Files.getOwner(key);
            var permissions = new ProcessBuilder(icacls, key.toString(), "/inheritance:r",
                    "/grant:r", owner.getName() + ":F")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectErrorStream(true).start();
            if (permissions.waitFor() != 0) throw new IOException();
            var rules = Files.getFileAttributeView(key, java.nio.file.attribute.AclFileAttributeView.class).getAcl();
            if (rules.size() != 1 || !rules.getFirst().principal().equals(owner)) {
                throw new IllegalStateException("개인용 파일 권한을 설정하지 못해 키를 기록하지 않았습니다.");
            }
        }
        var random = new SecureRandom();
        var encoder = Base64.getEncoder();
        byte[] aes = new byte[32], fingerprint = new byte[32];
        random.nextBytes(aes);
        random.nextBytes(fingerprint);
        Files.writeString(key, "activeVersion=1\naes.1=" + encoder.encodeToString(aes)
                + "\nfingerprint=" + encoder.encodeToString(fingerprint) + "\n",
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    }

    private static void validateKeys(Path file) throws IOException {
        var keys = new Properties();
        try (var input = Files.newInputStream(file)) {
            keys.load(input);
        }
        int active = Integer.parseInt(keys.getProperty("activeVersion"));
        if (active < 1 || !keys.containsKey("aes." + active) || !keys.containsKey("fingerprint")) throw new IOException();
        var seen = new HashSet<String>();
        for (String name : keys.stringPropertyNames()) {
            if (!name.startsWith("aes.") && !name.equals("fingerprint")) continue;
            if (name.startsWith("aes.") && Integer.parseInt(name.substring(4)) < 1) throw new IOException();
            byte[] raw = Base64.getDecoder().decode(keys.getProperty(name));
            if (raw.length != 32 || !seen.add(Base64.getEncoder().encodeToString(raw))) throw new IOException();
        }
    }
}
