package org.lsposed.hiddenapibypass;

import dalvik.system.PathClassLoader;

/* JADX INFO: loaded from: classes.dex */
public final class b extends PathClassLoader {
    public b() {
        super(System.getProperty("java.boot.class.path", "").split(":", 2)[0], null);
    }

    @Override // java.lang.ClassLoader
    public final Class loadClass(String str) throws ClassNotFoundException {
        if (Object.class.getName().equals(str)) {
            return Object.class;
        }
        try {
            return findClass(str);
        } catch (ClassNotFoundException unused) {
            if (a.a().getName().equals(str)) {
                return e.class;
            }
            if (a.e().getName().equals(str)) {
                return g.class;
            }
            return Class.class.getName().equals(str) ? d.class : super.loadClass(str);
        }
    }
}
