/*
 * ============================================================
 *  Cross-vendor ROM port fixes
 *  SPDX-License-Identifier: GPL-3.0-or-later
 *  License: GPLv3 + 禁止商业售卖/禁止加密闭源
 *  本项目完全免费，如果你花钱购买了此移植包，说明你被骗了！
 * ============================================================
 *
 * MergeFaceDex —— 把作者人脸桥（原 com.tb710.face 模块）的 dex 并进 fixall 的 classes.dex。
 *
 * 背景（2026-11-25 合并）：原来两个 LSP 模块 —— com.tb710.fixall + com.tb710.face；
 *   现在只留 1 个模块 APK，face 的 51 个类整体迁进 fixall。作者只给了 APK/dex（没有源码），
 *   jadx 反编译出来的 FaceEngineService.onTransact / FaceHalBridge 有降级重建（"th = th4;"、
 *   合成构造 stub、"Code duplicated"），重新编译必然改行为 ⇒ **不重新编译**，直接搬字节：
 *
 *   1) 字符串池里做等长替换（等长 ⇒ 所有 offset/索引不变，dex 结构不受影响）：
 *        "com/tb710/aiofix" (16B) -> "com/tb710/fixall" (16B)   ← 51 个类描述符
 *        "com.tb710.aiofix" (15B) -> "com.tb710.fixall" (15B)   ← SERVICE_PKG / SERVICE_CLS
 *                                                                  / IFaceEngine 描述符 / ACTION
 *      ⇒ 类名整体变成 com.tb710.fixall.*，与 fixall 已有类无重名；
 *        引擎服务 FQN 变成 com.tb710.fixall.FaceEngineService（manifest 里照这个写）。
 *   2) 再用 dexlib2 的 DexPool 把「作者 51 个类 + fixall 自己编译出来的类」重写进一个
 *      全新的 classes.dex：池子重新排序/重新编号，方法体、字段、注解、debug 信息原样搬运。
 *
 * 用法：java MergeFaceDex <face-author.dex> <fixall-classes.dex> <out-classes.dex>
 *       <out-classes.dex> 若与 <fixall-classes.dex> 同名则先写临时文件再替换。
 */
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore;
import com.android.tools.smali.dexlib2.writer.pool.DexPool;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class MergeFaceDex {

    private static final String OLD_SLASH = "com/tb710/aiofix";   // 16 bytes
    private static final String NEW_SLASH = "com/tb710/fixall";   // 16 bytes
    private static final String OLD_DOT = "com.tb710.aiofix";     // 15 bytes
    private static final String NEW_DOT = "com.tb710.fixall";     // 15 bytes

    /** 作者 dex 的类数（脚本侧会再核对一次） */
    private static final int WANT_FACE_CLASSES = 51;

    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            System.err.println("usage: MergeFaceDex <face-author.dex> <fixall-classes.dex> <out.dex>");
            System.exit(2);
        }
        byte[] faceRaw = readAll(args[0]);
        byte[] renamed = renameInPlace(faceRaw);
        File tmpFace = File.createTempFile("face-renamed", ".dex");
        tmpFace.deleteOnExit();
        FileOutputStream fos = new FileOutputStream(tmpFace);
        try {
            fos.write(renamed);
        } finally {
            fos.close();
        }

        Opcodes opcodes = Opcodes.getDefault();
        DexBackedDexFile faceDf = DexFileFactory.loadDexFile(tmpFace, opcodes);
        DexBackedDexFile modDf = DexFileFactory.loadDexFile(new File(args[1]), opcodes);

        List<ClassDef> faceClasses = new ArrayList<ClassDef>();
        for (ClassDef cd : faceDf.getClasses()) {
            faceClasses.add(cd);
        }
        if (faceClasses.size() != WANT_FACE_CLASSES) {
            System.err.println("ERROR: face classes = " + faceClasses.size()
                    + ", want " + WANT_FACE_CLASSES);
            System.exit(1);
        }
        for (ClassDef cd : faceClasses) {
            if (!cd.getType().startsWith("Lcom/tb710/fixall/")) {
                System.err.println("ERROR: face class not renamed: " + cd.getType());
                System.exit(1);
            }
        }

        DexPool pool = new DexPool(opcodes);
        Set<String> seen = new HashSet<String>();
        int nFace = 0, nMod = 0, dup = 0;
        for (ClassDef cd : faceClasses) {
            if (!seen.add(cd.getType())) {
                System.err.println("ERROR: duplicate class in face dex: " + cd.getType());
                System.exit(1);
            }
            pool.internClass(cd);
            nFace++;
        }
        for (ClassDef cd : modDf.getClasses()) {
            if (!seen.add(cd.getType())) {
                System.err.println("duplicate class (kept first): " + cd.getType());
                dup++;
                continue;
            }
            pool.internClass(cd);
            nMod++;
        }

        MemoryDataStore store = new MemoryDataStore();
        pool.writeTo(store);
        byte[] out = store.getData();

        File outFile = new File(args[2]);
        File tmpOut = new File(outFile.getAbsolutePath() + ".tmp");
        FileOutputStream o = new FileOutputStream(tmpOut);
        try {
            o.write(out);
        } finally {
            o.close();
        }
        if (!tmpOut.renameTo(outFile)) {
            // Windows 上覆盖已有文件可能失败：删了再改名
            outFile.delete();
            if (!tmpOut.renameTo(outFile)) {
                System.err.println("ERROR: cannot write " + outFile);
                System.exit(1);
            }
        }

        System.out.println("face classes   = " + nFace);
        System.out.println("module classes = " + nMod + " (dups skipped: " + dup + ")");
        System.out.println("merged classes = " + (nFace + nMod));
        System.out.println("merged dex     = " + out.length + " bytes");
        boolean hasEngine = false, hasBridge = false, hasHook = false, hasRetry = false;
        for (String t : seen) {
            if (t.equals("Lcom/tb710/fixall/FaceEngineService;")) hasEngine = true;
            if (t.equals("Lcom/tb710/fixall/FaceHalBridge;")) hasBridge = true;
            if (t.equals("Lcom/tb710/fixall/Hook;")) hasHook = true;
            if (t.equals("Lcom/tb710/fixall/EnumRetryHook;")) hasRetry = true;
        }
        System.out.println("FaceEngineService=" + hasEngine + " FaceHalBridge=" + hasBridge
                + " Hook=" + hasHook + " EnumRetryHook=" + hasRetry);
        if (!(hasEngine && hasBridge && hasHook && hasRetry)) {
            System.err.println("ERROR: merged dex is missing one of the expected classes");
            System.exit(1);
        }
    }

    private static byte[] readAll(String path) throws Exception {
        File f = new File(path);
        ByteArrayOutputStream bos = new ByteArrayOutputStream((int) f.length());
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[65536];
            int r;
            while ((r = in.read(buf)) > 0) {
                bos.write(buf, 0, r);
            }
        } finally {
            in.close();
        }
        return bos.toByteArray();
    }

    /** 等长字符串替换：旧/新长度必须一致，否则动静太大（offset 全会变）。 */
    private static byte[] renameInPlace(byte[] in) {
        byte[] oldS = OLD_SLASH.getBytes(StandardCharsets.US_ASCII);
        byte[] newS = NEW_SLASH.getBytes(StandardCharsets.US_ASCII);
        byte[] oldD = OLD_DOT.getBytes(StandardCharsets.US_ASCII);
        byte[] newD = NEW_DOT.getBytes(StandardCharsets.US_ASCII);
        if (oldS.length != newS.length || oldD.length != newD.length) {
            throw new IllegalStateException("replacement must keep the same byte length");
        }
        byte[] out = in.clone();
        int nS = replaceAll(out, oldS, newS);
        int nD = replaceAll(out, oldD, newD);
        System.out.println("renamed: '" + OLD_SLASH + "' x" + nS + ", '" + OLD_DOT + "' x" + nD);
        if (nS != WANT_FACE_CLASSES) {
            throw new IllegalStateException("type prefix hits = " + nS + ", want " + WANT_FACE_CLASSES);
        }
        if (nD != 5) {
            throw new IllegalStateException("string hits = " + nD + ", want 5");
        }
        return out;
    }

    private static int replaceAll(byte[] buf, byte[] from, byte[] to) {
        int n = 0;
        for (int i = 0; i + from.length <= buf.length; i++) {
            boolean hit = true;
            for (int j = 0; j < from.length; j++) {
                if (buf[i + j] != from[j]) {
                    hit = false;
                    break;
                }
            }
            if (hit) {
                System.arraycopy(to, 0, buf, i, to.length);
                n++;
                i += from.length - 1;
            }
        }
        return n;
    }
}
