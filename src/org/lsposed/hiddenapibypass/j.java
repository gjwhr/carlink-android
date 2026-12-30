package org.lsposed.hiddenapibypass;

import dalvik.system.VMRuntime;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import sun.misc.Unsafe;

/* JADX INFO: loaded from: classes.dex */
public abstract class j {

    /* JADX INFO: renamed from: a, reason: collision with root package name */
    public static final Unsafe f8134a;

    /* JADX INFO: renamed from: b, reason: collision with root package name */
    public static final long f8135b;

    /* JADX INFO: renamed from: c, reason: collision with root package name */
    public static final long f8136c;

    /* JADX INFO: renamed from: d, reason: collision with root package name */
    public static final long f8137d;

    /* JADX INFO: renamed from: e, reason: collision with root package name */
    public static final long f8138e;

    /* JADX INFO: renamed from: f, reason: collision with root package name */
    public static final long f8139f;

    static {
        long jObjectFieldOffset;
        try {
            Unsafe unsafe = (Unsafe) Unsafe.class.getDeclaredMethod("getUnsafe", null).invoke(null, null);
            f8134a = unsafe;
            b bVar = new b();
            Class clsLoadClass = bVar.loadClass(a.a().getName());
            Class clsLoadClass2 = bVar.loadClass(a.e().getName());
            Class clsLoadClass3 = bVar.loadClass(Class.class.getName());
            f8135b = unsafe.objectFieldOffset(clsLoadClass.getDeclaredField("artMethod"));
            unsafe.objectFieldOffset(clsLoadClass.getDeclaredField("declaringClass"));
            f8136c = unsafe.objectFieldOffset(clsLoadClass2.getDeclaredField("artFieldOrMethod"));
            try {
                jObjectFieldOffset = unsafe.objectFieldOffset(clsLoadClass3.getDeclaredField("fields"));
            } catch (NoSuchFieldException unused) {
                Unsafe unsafe2 = f8134a;
                jObjectFieldOffset = unsafe2.objectFieldOffset(clsLoadClass3.getDeclaredField("iFields"));
                unsafe2.objectFieldOffset(clsLoadClass3.getDeclaredField("sFields"));
            }
            Unsafe unsafe3 = f8134a;
            long jObjectFieldOffset2 = unsafe3.objectFieldOffset(clsLoadClass3.getDeclaredField("methods"));
            f8137d = jObjectFieldOffset2;
            Method declaredMethod = h.class.getDeclaredMethod("a", null);
            Method declaredMethod2 = h.class.getDeclaredMethod("b", null);
            declaredMethod.setAccessible(true);
            declaredMethod2.setAccessible(true);
            MethodHandle methodHandleUnreflect = MethodHandles.lookup().unreflect(declaredMethod);
            MethodHandle methodHandleUnreflect2 = MethodHandles.lookup().unreflect(declaredMethod2);
            long j4 = f8136c;
            long j10 = unsafe3.getLong(methodHandleUnreflect, j4);
            long j11 = unsafe3.getLong(methodHandleUnreflect2, j4);
            long j12 = unsafe3.getLong(h.class, jObjectFieldOffset2);
            long j13 = j11 - j10;
            f8138e = j13;
            f8139f = (j10 - j12) - j13;
            Field declaredField = h.class.getDeclaredField("i");
            Field declaredField2 = h.class.getDeclaredField("j");
            declaredField.setAccessible(true);
            declaredField2.setAccessible(true);
            MethodHandle methodHandleUnreflectGetter = MethodHandles.lookup().unreflectGetter(declaredField);
            MethodHandle methodHandleUnreflectGetter2 = MethodHandles.lookup().unreflectGetter(declaredField2);
            unsafe3.getLong(methodHandleUnreflectGetter, j4);
            unsafe3.getLong(methodHandleUnreflectGetter2, j4);
            unsafe3.getLong(h.class, jObjectFieldOffset);
        } catch (ReflectiveOperationException e3) {
            throw new ExceptionInInitializerError(e3);
        }
    }

    public static Object a(Class cls, Object obj, String str, Object... objArr) throws NoSuchMethodException, java.lang.reflect.InvocationTargetException, IllegalAccessException {
        if (obj != null && !cls.isInstance(obj)) {
            throw new IllegalArgumentException("this object is not an instance of the given class");
        }
        Method declaredMethod = f.class.getDeclaredMethod("invoke", Object[].class);
        declaredMethod.setAccessible(true);
        Unsafe unsafe = f8134a;
        long j4 = unsafe.getLong(cls, f8137d);
        if (j4 == 0) {
            throw new NoSuchMethodException("Cannot find matching method");
        }
        int i5 = unsafe.getInt(j4);
        for (int i10 = 0; i10 < i5; i10++) {
            f8134a.putLong(declaredMethod, f8135b, (((long) i10) * f8138e) + j4 + f8139f);
            if (str.equals(declaredMethod.getName()) && i.a(declaredMethod.getParameterTypes(), objArr)) {
                return declaredMethod.invoke(obj, objArr);
            }
        }
        throw new NoSuchMethodException("Cannot find matching method");
    }

    public static boolean b(String... strArr) {
        try {
            a(VMRuntime.class, a(VMRuntime.class, null, "getRuntime", new Object[0]), "setHiddenApiExemptions", new Object[] { strArr });
            return true;
        } catch (ReflectiveOperationException unused) {
            return false;
        }
    }
}

