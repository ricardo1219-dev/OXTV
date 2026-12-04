package com.github.unidbg.linux.android.dvm.jni;

import com.github.unidbg.linux.android.dvm.*;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

// java.io stream constructors run on the host. Resolve guest app data in the
// same per-emulator root as Android filesystem calls, including first writes.
public final class GuestFileAccess extends ProxyJni {
    public GuestFileAccess(ProxyClassLoader loader, ProxyDvmObjectVisitor visitor, Jni fallback) {
        super(loader, visitor, fallback);
    }

    @Override
    public DvmObject<?> newObject(BaseVM vm, DvmClass type, DvmMethod method, VarArg args) {
        String path = "java/io/File".equals(type.getClassName()) ? null : guestPath(method, args);
        return path == null ? super.newObject(vm, type, method, args) : open(vm, type, method, args, path);
    }

    @Override
    public DvmObject<?> newObjectV(BaseVM vm, DvmClass type, DvmMethod method, VaList args) {
        String path = "java/io/File".equals(type.getClassName()) ? null : guestPath(method, args);
        return path == null ? super.newObjectV(vm, type, method, args) : open(vm, type, method, args, path);
    }

    private static String guestPath(DvmMethod method, VarArg args) {
        String descriptor = method.getArgs();
        if (!(descriptor.equals("(Ljava/lang/String;)V") || descriptor.equals("(Ljava/lang/String;Z)V")
                || descriptor.equals("(Ljava/io/File;)V") || descriptor.equals("(Ljava/io/File;Z)V"))) return null;
        DvmObject<?> arg = args.getObjectArg(0);
        if (arg == null) return null;
        Object value = arg.getValue();
        String path = value instanceof File ? ((File) value).getPath() : (String) value;
        return isAppData(path) ? path : null;
    }

    private static boolean isAppData(String path) {
        return path.startsWith("/data/data/com.winbox/cache/") || path.startsWith("/data/data/com.winbox/files/");
    }

    private static Path resolve(BaseVM vm, String path) throws IOException {
        Path root = vm.getEmulator().getFileSystem().getRootDir().toPath().toRealPath();
        return resolveAppFile(root, path);
    }

    static Path resolveAppFile(Path root, String path) throws IOException {
        if (!isAppData(path)) throw new IOException("Invalid guest app data path");
        Path target = root.resolve(path.substring(1));
        Path allowed = root.resolve(path.startsWith("/data/data/com.winbox/cache/")
                ? "data/data/com.winbox/cache" : "data/data/com.winbox/files");
        if (!target.equals(target.normalize()) || !target.startsWith(allowed)) {
            throw new IOException("Invalid guest app data path");
        }
        for (Path entry = target; !entry.equals(root); entry = entry.getParent()) {
            if (Files.isSymbolicLink(entry)) throw new IOException("Unexpected link in guest app data");
        }
        return target;
    }

    // unidbg's proxy can hand us a plain File whose path is in Android's namespace.
    // Query and change the same on-disk file that the stream constructors use.
    private static Boolean fileOperation(BaseVM vm, DvmObject<?> object, DvmMethod method) {
        if (!(object.getValue() instanceof File file) || !isAppData(file.getPath())
                || !method.getArgs().equals("()Z")) return null;
        try {
            File target = resolve(vm, file.getPath()).toFile();
            return switch (method.getMethodName()) {
                case "exists" -> target.exists();
                case "isDirectory" -> target.isDirectory();
                case "isFile" -> target.isFile();
                case "mkdirs" -> target.mkdirs();
                case "mkdir" -> target.mkdir();
                case "delete" -> target.delete();
                case "setReadOnly" -> target.setReadOnly();
                case "canRead" -> target.canRead();
                case "canWrite" -> target.canWrite();
                default -> null;
            };
        } catch (IOException invalidPath) {
            return false;
        }
    }

    @Override
    public boolean callBooleanMethod(BaseVM vm, DvmObject<?> object, DvmMethod method, VarArg args) {
        Boolean result = fileOperation(vm, object, method);
        return result != null ? result : super.callBooleanMethod(vm, object, method, args);
    }

    @Override
    public boolean callBooleanMethodV(BaseVM vm, DvmObject<?> object, DvmMethod method, VaList args) {
        Boolean result = fileOperation(vm, object, method);
        return result != null ? result : super.callBooleanMethodV(vm, object, method, args);
    }

    private static DvmObject<?> open(BaseVM vm, DvmClass type, DvmMethod method, VarArg args, String path) {
        try {
            Path target = resolve(vm, path);
            if ("java/io/FileInputStream".equals(type.getClassName())) {
                return type.newObject(new FileInputStream(target.toFile()));
            }
            boolean append = method.getArgs().endsWith(";Z)V") && args.getIntArg(1) != 0;
            return type.newObject(new FileOutputStream(target.toFile(), append));
        } catch (IOException e) {
            vm.throwException(ProxyDvmObject.createObject(vm, e));
            return null;
        }
    }
}
