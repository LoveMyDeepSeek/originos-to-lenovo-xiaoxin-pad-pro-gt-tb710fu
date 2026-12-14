/*
 * ============================================================
 *  Cross-vendor ROM port fixes
 *  SPDX-License-Identifier: GPL-3.0-or-later
 *  License: GPLv3 + 禁止商业售卖/禁止加密闭源
 * ============================================================
 *
 * DexCheck —— 用 dexlib2 把 classes.dex 整体重新加载一遍（不是 dexdump 的文本解析）：
 *   · 打印 class_defs 数量
 *   · 逐类逐方法把所有指令解出来（能全解 = 结构/索引/指令流自洽）
 *   · 打印人脸桥（并入前是 com.tb710.face 模块）关键类的存在性
 *
 * 用法：java DexCheck <classes.dex> [--list-face]
 */
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MethodImplementation;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class DexCheck {

    private static List<Method> iterableOf(Iterable<? extends Method> a, Iterable<? extends Method> b) {
        List<Method> out = new ArrayList<Method>();
        for (Method m : a) { out.add(m); }
        for (Method m : b) { out.add(m); }
        return out;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: DexCheck <classes.dex> [--list-face]");
            System.exit(2);
        }
        boolean listFace = args.length > 1 && "--list-face".equals(args[1]);
        DexBackedDexFile df = DexFileFactory.loadDexFile(new File(args[0]), Opcodes.getDefault());
        int classes = 0, methods = 0, insns = 0;
        List<String> face = new ArrayList<String>();
        for (ClassDef cd : df.getClasses()) {
            classes++;
            String t = cd.getType();
            if (t.startsWith("Lcom/tb710/fixall/Face") || t.equals("Lcom/tb710/fixall/Hook;")
                    || t.equals("Lcom/tb710/fixall/EnumRetryHook;")) {
                face.add(t);
            }
            for (Method m : iterableOf(cd.getDirectMethods(), cd.getVirtualMethods())) {
                methods++;
                MethodImplementation mi = m.getImplementation();
                if (mi == null) {
                    continue;
                }
                for (Instruction insn : mi.getInstructions()) {
                    // 只要取到对象就说明指令流解出来了；这里顺手数一下
                    insn.getCodeUnits();
                    insns++;
                }
                for (Object tb : mi.getTryBlocks()) { tb.hashCode(); }
                for (Object dbg : mi.getDebugItems()) { dbg.hashCode(); }
            }
        }
        System.out.println("class_defs    = " + classes);
        System.out.println("methods       = " + methods);
        System.out.println("instructions  = " + insns);
        System.out.println("face-ish      = " + face.size());
        Collections.sort(face);
        if (listFace) {
            for (String t : face) {
                System.out.println("  " + t);
            }
        }
        boolean[] need = new boolean[6];
        String[] keys = {
            "Lcom/tb710/fixall/Hook;",
            "Lcom/tb710/fixall/FaceHalBridge;",
            "Lcom/tb710/fixall/FaceHalBridge$19$1;",
            "Lcom/tb710/fixall/FaceEngineService;",
            "Lcom/tb710/fixall/FaceProtocol;",
            "Lcom/tb710/fixall/FaceUnlockHook;",
        };
        int ok = 0;
        for (String k : keys) {
            boolean found = face.contains(k);
            System.out.println((found ? "  OK   " : "  MISS ") + k);
            if (found) {
                ok++;
            }
        }
        System.exit(ok == keys.length ? 0 : 1);
    }
}
