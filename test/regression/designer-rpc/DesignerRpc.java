// The Designer's calls to the module without a Designer: a Designer session signed in over HTTP as the
// Designer does it (POST /data/designer/login/classic, then the platform's projects RPC setProject),
// and the module's own GitScriptInterface called over the gateway's RPC endpoint with the module's own
// serializer. The gateway sees a Designer session with a project open, so the module's user and project
// checks run as they do for a person's click. The Swing side is not covered.
//
// Run inside the gateway container by designer-rpc.js, on the gateway's own Java and jars, which are
// reached by reflection: this file compiles with the JDK alone, whichever Ignition it is run against.
// Lines in: "user project password" first, then "method arg arg ..." per call; fields are tab-separated
// base64, a list is its items' base64 joined with commas. One JSON line out for each: {"ms", "value"}
// or {"ms", "error"}; a Dataset is a list of rows. The password comes on stdin, never in argv.
//   java -cp <this folder>:<lib/core/common/*> DesignerRpc <gateway url> <the installed .modl>
import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.zip.*;

public final class DesignerRpc {
    private static final String IGNITION = "com.inductiveautomation.ignition.common.";
    private static final String MODULE = "com.operametrix.ignition.git";
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private static String gateway;
    private static String session;
    private static String open;

    public static void main(String[] a) throws Exception {
        gateway = a[0];
        Class<?> api = moduleApi(Path.of(a[1]));
        PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String[] who = in.readLine().split("\t");
        out.println(answer(() -> {
            login(text(who[0]), text(who[2]));
            open = text(who[1]);
            Class<?> projects = Class.forName(IGNITION + "project.ProjectsRpc");
            return send(projects, "ignition", "projects", "setProject", text(who[1]), true);
        }));
        for (String line; (line = in.readLine()) != null; ) {
            String[] f = line.split("\t", -1);
            out.println(answer(() -> call(api, text(f[0]), Arrays.copyOfRange(f, 1, f.length))));
        }
    }

    private static String text(String b64) {
        return new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8);
    }

    /** GitScriptInterface out of the module file the gateway runs. */
    private static Class<?> moduleApi(Path modl) throws Exception {
        try (ZipFile z = new ZipFile(modl.toFile())) {
            ZipEntry jar = z.stream().filter(e -> e.getName().matches("common-\\d.*\\.jar")).findFirst().orElseThrow();
            Path copy = Files.createTempFile("git-common", ".jar");
            copy.toFile().deleteOnExit();
            try (InputStream in = z.getInputStream(jar)) {
                Files.copy(in, copy, StandardCopyOption.REPLACE_EXISTING);
            }
            return new URLClassLoader(new URL[] {copy.toUri().toURL()}).loadClass(MODULE + ".GitScriptInterface");
        }
    }

    private static void login(String user, String password) throws Exception {
        HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(gateway
                        + "/data/designer/login/classic?build_number=0&timezone_id=UTC&remote_host=localhost"))
                .header("Content-Type", "application/json;charset=UTF-8").header("X-Ignition-Scope", "D")
                .POST(HttpRequest.BodyPublishers.ofString("{\"username\":" + json(user) + ",\"password\":"
                        + json(password) + "}")).build(), HttpResponse.BodyHandlers.ofString());
        Matcher id = Pattern.compile("\"sessionId\"\\s*:\\s*\"([^\"]+)\"").matcher(r.body());
        if (r.statusCode() != 200 || !id.find()) {
            throw new IOException("Designer login: HTTP " + r.statusCode() + " and no session");
        }
        session = id.group(1);
    }

    /**
     * What the Designer itself does with the open project, over the platform's own projects RPC:
     * {@code read path file} is the file of a resource as the gateway runs it, or null. {@code edit ref ready ms path file}
     * makes the file ready, waits for the git ref (a file) to move, as a pull moves it, and then for ms saves that file again
     * and again (three times at least) as File > Save does, one numbered line more each time; it answers how many saves went through.
     */
    private static Object platform(String what, String[] args) throws Exception {
        if (what.equals("read")) {
            Object found = resource(args[0]);
            return found == null ? null : data(found, args[1]);
        }
        String path = args[3];
        String file = args[4];
        Object found = resource(path);
        if (!what.equals("edit") || found == null) {
            throw new IOException(what + ": no resource " + path);
        }
        String rc = IGNITION + "resourcecollection.";
        Class<?> type = Class.forName(rc + "Resource");
        Method modify = Class.forName(rc + "ChangeOperation").getMethod("newModifyOp", type, Class.forName(rc + "ResourceSignature"));
        Class<?> projects = Class.forName(IGNITION + "project.ProjectsRpc");
        long end = moved(args[0], args[1]) + Long.parseLong(args[2]);
        int saved = 0;
        while (System.currentTimeMillis() < end || saved < 3) {
            Object builder = type.getMethod("toBuilder").invoke(found);
            String text = data(found, file) + "save = " + saved + "\n";
            builder.getClass().getMethod("putData", String.class, byte[].class)
                    .invoke(builder, file, text.getBytes(StandardCharsets.UTF_8));
            Object now = builder.getClass().getMethod("build").invoke(builder);
            Object change = modify.invoke(null, now, type.getMethod("getResourceSignature").invoke(found));
            send(projects, "ignition", "projects", "push", new ArrayList<>(List.of(change)));
            saved++;
            // As a Designer after a save: what the gateway now holds is what the next save builds on.
            found = resource(path);
        }
        return saved;
    }

    /** {@code disk:edit ref ready ms file}: as {@code platform:edit}, by writing to the file itself. */
    private static Object disk(String[] args) throws Exception {
        long end = moved(args[0], args[1]) + Long.parseLong(args[2]);
        int written = 0;
        while (System.currentTimeMillis() < end) {
            Files.writeString(Path.of(args[3]), "write = " + written + "\n", StandardOpenOption.APPEND);
            written++;
            Thread.sleep(3);
        }
        return written;
    }

    private static long moved(String ref, String ready) throws Exception {
        Path f = Path.of(ref);
        String was = Files.readString(f);
        Files.writeString(Path.of(ready), "");
        long until = System.currentTimeMillis() + 30_000;
        while (!Files.exists(f) || Files.readString(f).equals(was)) {
            if (System.currentTimeMillis() > until) {
                throw new IOException(ref + " did not move in 30 s");
            }
            Thread.onSpinWait();
        }
        return System.currentTimeMillis();
    }

    /** The resource at module/type/folder path, as the gateway holds the open project now. */
    private static Object resource(String path) throws Exception {
        Object project = null;
        // Ignition answers null for a moment while it applies a change to the project (seen with the old import too).
        for (int i = 0; project == null && i < 50; i++) {
            Thread.sleep(i == 0 ? 0 : 100);
            project = send(Class.forName(IGNITION + "project.ProjectsRpc"), "ignition", "projects", "loadProject", open);
        }
        Class<?> type = Class.forName(IGNITION + "resourcecollection.Resource");
        for (Object r : ((Map<?, ?>) project.getClass().getMethod("getAllResources").invoke(project)).values()) {
            Object at = type.getMethod("getResourcePath").invoke(r);
            Class<?> p = at.getClass();
            if (path.equals(p.getMethod("getModuleId").invoke(at) + "/" + p.getMethod("getType").invoke(at) + "/"
                    + p.getMethod("getFolderPath").invoke(at))) {
                return r;
            }
        }
        return null;
    }

    private static String data(Object resource, String file) throws Exception {
        Object d = ((Optional<?>) Class.forName(IGNITION + "resourcecollection.Resource").getMethod("getData", String.class)
                .invoke(resource, file)).orElse(null);
        return d == null ? null : new String((byte[]) d.getClass().getMethod("getBytes").invoke(d), StandardCharsets.UTF_8);
    }

    private static Object call(Class<?> api, String fn, String[] args) throws Exception {
        if (fn.startsWith("platform:") || fn.startsWith("disk:")) {
            String[] t = new String[args.length];
            for (int i = 0; i < t.length; i++) {
                t[i] = text(args[i]);
            }
            return fn.startsWith("disk:") ? disk(t) : platform(fn.substring(9), t);
        }
        for (Method m : api.getMethods()) {
            if (m.getName().equals(fn) && m.getParameterCount() == args.length) {
                Object[] p = new Object[args.length];
                for (int i = 0; i < p.length; i++) {
                    Class<?> t = m.getParameterTypes()[i];
                    p[i] = t == boolean.class ? (Object) Boolean.valueOf(text(args[i]))
                            : t == long.class ? (Object) Long.valueOf(text(args[i]))
                            : t == int.class ? (Object) Integer.valueOf(text(args[i]))
                            : t == List.class ? list(args[i]) : text(args[i]);
                }
                return send(api, MODULE, MODULE, fn, p);
            }
        }
        throw new IllegalArgumentException("GitScriptInterface has no " + fn + " with " + args.length + " arguments");
    }

    private static List<String> list(String items) {
        List<String> out = new ArrayList<>();
        for (String i : items.isEmpty() ? new String[0] : items.split(",")) {
            out.add(text(i));
        }
        return out;
    }

    private static Object send(Class<?> api, String moduleId, String packageId, String fn, Object... args) throws Exception {
        Class<?> callType = Class.forName(IGNITION + "rpc.RpcCall");
        Object call = callType.getConstructor(String.class, String.class, String.class).newInstance(moduleId, packageId, fn);
        Object serializer = api.getField("SERIALIZER").get(null);
        Class<?> client = Class.forName(IGNITION + "rpc.ClientRpcSerializer");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        client.getMethod("writeParameters", OutputStream.class, callType, Object[].class).invoke(serializer, body, call, args);
        HttpResponse<InputStream> r = HTTP.send(HttpRequest.newBuilder(URI.create(gateway + "/data/rpc/" + moduleId + "/"
                        + packageId + "/" + fn)).header("Content-Type", "application/octet-stream")
                .header("X-Ignition-Session", session).header("X-Ignition-Scope", "D")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = r.body()) {
            if (r.statusCode() != 200) {
                throw new IOException(fn + ": HTTP " + r.statusCode());
            }
            // What the module threw comes back as a value; the Designer's proxy throws it, and so does this.
            Object v = client.getMethod("readReturnValue", InputStream.class, callType).invoke(serializer, in, call);
            if (v instanceof Exception) {
                throw (Exception) v;
            }
            return v;
        }
    }

    private interface Work {
        Object run() throws Exception;
    }

    private static String answer(Work w) {
        long t = System.nanoTime();
        String said;
        try {
            said = "\"value\":" + value(w.run());
        } catch (Throwable e) {
            Throwable c = e instanceof InvocationTargetException && e.getCause() != null ? e.getCause() : e;
            said = "\"error\":" + json(c.getMessage() == null ? c.toString() : c.getMessage());
        }
        return "{\"ms\":" + (System.nanoTime() - t) / 1_000_000 + "," + said + "}";
    }

    private static String value(Object v) throws Exception {
        if (v == null || v instanceof Boolean || v instanceof Number) {
            return String.valueOf(v);
        }
        StringJoiner out = new StringJoiner(",", "[", "]");
        if (v instanceof Collection) {
            for (Object o : (Collection<?>) v) {
                out.add(value(o));
            }
            return out.toString();
        }
        Class<?> dataset = Class.forName(IGNITION + "Dataset");
        if (!dataset.isInstance(v)) {
            return json(v.toString());
        }
        int cols = (int) dataset.getMethod("getColumnCount").invoke(v);
        for (int r = 0; r < (int) dataset.getMethod("getRowCount").invoke(v); r++) {
            StringJoiner row = new StringJoiner(",", "{", "}");
            for (int c = 0; c < cols; c++) {
                row.add(json((String) dataset.getMethod("getColumnName", int.class).invoke(v, c)) + ":"
                        + value(dataset.getMethod("getValueAt", int.class, int.class).invoke(v, r, c)));
            }
            out.add(row.toString());
        }
        return out.toString();
    }

    private static String json(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') {
                b.append('\\').append(c);
            } else if (c < ' ') {
                b.append(String.format("\\u%04x", (int) c));
            } else {
                b.append(c);
            }
        }
        return b.append('"').toString();
    }
}
