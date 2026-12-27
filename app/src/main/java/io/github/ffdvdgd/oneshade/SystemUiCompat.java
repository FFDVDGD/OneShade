package io.github.ffdvdgd.oneshade;

import android.view.MotionEvent;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Runtime reflection and R8-resilient signature matching helpers for SystemUI / Oplus private APIs.
 *
 * <p>Prefers exact names and known ColorOS parameter layouts first so verified devices follow the
 * exact primary path, while tolerating R8 {@code $N} method renaming, parameter reordering,
 * superclass placement, and minor ColorOS version differences on other devices.
 */
final class SystemUiCompat {
    private SystemUiCompat() {}

    static boolean matchesMethodName(String actual, String base) {
        if (actual.equals(base)) return true;
        int len = base.length();
        if (actual.length() <= len + 1 || !actual.startsWith(base) || actual.charAt(len) != '$') {
            return false;
        }
        for (int i = len + 1; i < actual.length(); i++) {
            char c = actual.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    static Class<?> findClassOrNull(String name, ClassLoader loader) {
        try {
            return Class.forName(name, false, loader);
        } catch (ClassNotFoundException | LinkageError ignored) {
            return null;
        }
    }

    static Class<?> findFirstClass(String[] candidates, ClassLoader loader) {
        for (String name : candidates) {
            Class<?> found = findClassOrNull(name, loader);
            if (found != null) return found;
        }
        return null;
    }

    static boolean isFrameworkBase(Class<?> type) {
        if (type == null || type == Object.class) return true;
        String name = type.getName();
        return name.startsWith("android.") || name.startsWith("java.");
    }

    static List<Method> findMethods(Class<?> type, String baseName, boolean walkSuper) {
        List<Method> result = new ArrayList<>();
        Set<String> seenSignatures = new HashSet<>();
        for (Class<?> current = type; current != null && !isFrameworkBase(current);
                current = walkSuper ? current.getSuperclass() : null) {
            for (Method method : current.getDeclaredMethods()) {
                if (!Modifier.isAbstract(method.getModifiers())
                        && matchesMethodName(method.getName(), baseName)) {
                    String signature = method.getName() + Arrays.toString(method.getParameterTypes());
                    if (seenSignatures.add(signature)) {
                        method.setAccessible(true);
                        result.add(method);
                    }
                }
            }
        }
        return result;
    }

    static List<Method> findZeroArgMethods(Class<?> type, String baseName, boolean walkSuper) {
        List<Method> result = new ArrayList<>();
        for (Class<?> current = type; current != null && !isFrameworkBase(current);
                current = walkSuper ? current.getSuperclass() : null) {
            for (Method method : current.getDeclaredMethods()) {
                if (!Modifier.isAbstract(method.getModifiers())
                        && method.getParameterCount() == 0
                        && matchesMethodName(method.getName(), baseName)) {
                    method.setAccessible(true);
                    result.add(method);
                }
            }
            if (!result.isEmpty()) break;
        }
        return result;
    }

    static Method findZeroArgReturning(Class<?> type, String baseName, Class<?>... returnTypes) {
        Method r8Fallback = null;
        int r8Count = 0;
        for (Class<?> current = type; current != null && !isFrameworkBase(current);
                current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (Modifier.isAbstract(method.getModifiers())
                        || method.getParameterCount() != 0
                        || !matchesMethodName(method.getName(), baseName)) {
                    continue;
                }
                if (!matchesAnyType(method.getReturnType(), returnTypes)) continue;
                method.setAccessible(true);
                if (method.getName().equals(baseName)) return method;
                r8Fallback = method;
                r8Count++;
            }
            if (r8Count == 1) return r8Fallback;
            if (r8Count > 1) return null;
        }
        return null;
    }

    private static boolean matchesAnyType(Class<?> actual, Class<?>[] expected) {
        if (expected == null || expected.length == 0) return true;
        for (Class<?> type : expected) {
            if (type == actual || type.isAssignableFrom(actual)) return true;
        }
        return false;
    }

    static int findParamIndex(Method method, Class<?> wantedType, int preferredIndex) {
        Class<?>[] params = method.getParameterTypes();
        if (preferredIndex >= 0 && preferredIndex < params.length
                && params[preferredIndex] == wantedType) {
            return preferredIndex;
        }
        int match = -1;
        for (int i = 0; i < params.length; i++) {
            if (params[i] == wantedType) {
                if (match >= 0) return -1;
                match = i;
            }
        }
        return match;
    }

    static int findNotificationFlingExpandIndex(Method method) {
        Class<?>[] params = method.getParameterTypes();
        int firstBool = -1;
        int boolCount = 0;
        for (int i = 0; i < params.length; i++) {
            if (params[i] == boolean.class) {
                if (firstBool < 0) firstBool = i;
                boolCount++;
            }
        }
        if (boolCount == 0) return -1;
        if (boolCount == 1) return firstBool;
        // Standard un-reordered AOSP signatures: fling(vel, expand, falsing) and
        // fling(vel, expand, collapseSpeedUpFactor, falsing).
        if (params.length == 3 && params[0] == float.class
                && params[1] == boolean.class && params[2] == boolean.class) {
            return 1;
        }
        if (params.length == 4 && params[0] == float.class && params[1] == boolean.class
                && params[2] == float.class && params[3] == boolean.class) {
            return 1;
        }
        // ColorOS 17: the first boolean selects max panel height vs zero.
        if (Arrays.equals(params, new Class<?>[]{String.class, float.class, boolean.class,
                boolean.class, float.class})) {
            return 2;
        }
        // ColorOS / R8 layout where index 3 carries expand.
        if (params.length > 3 && params[3] == boolean.class) {
            return 3;
        }
        return firstBool;
    }

    static int[] findEarlyTouchMoveIndices(Method method) {
        Class<?>[] params = method.getParameterTypes();
        if (params.length >= 3 && params[0] == float.class && params[2] == boolean.class) {
            return new int[]{0, 2};
        }
        int floatIdx = findParamIndex(method, float.class, -1);
        int boolIdx = findParamIndex(method, boolean.class, -1);
        if (floatIdx >= 0 && boolIdx >= 0) {
            return new int[]{floatIdx, boolIdx};
        }
        return null;
    }

    static Class<?> findTouchHandlerClass(Class<?> pager, ClassLoader loader) {
        Class<?> exact = findClassOrNull(pager.getName() + "$TouchHandler", loader);
        if (exact != null && hasTouchHandlerMethods(exact)) return exact;
        for (Class<?> inner : pager.getDeclaredClasses()) {
            if (hasTouchHandlerMethods(inner)) return inner;
        }
        for (Class<?> current = pager; current != null && !isFrameworkBase(current);
                current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                Class<?> fieldType = field.getType();
                if (!fieldType.isPrimitive() && !isFrameworkBase(fieldType)
                        && hasTouchHandlerMethods(fieldType)) {
                    return fieldType;
                }
            }
        }
        return null;
    }

    private static boolean hasTouchHandlerMethods(Class<?> type) {
        return findTouchMethod(type, "onInterceptTouchEvent") != null
                && findTouchMethod(type, "onTouchEvent") != null;
    }

    static Method findTouchMethod(Class<?> type, String name) {
        for (Class<?> current = type; current != null && !isFrameworkBase(current);
                current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (Modifier.isAbstract(method.getModifiers())) continue;
                if (!method.getName().equals(name)) continue;
                Class<?>[] params = method.getParameterTypes();
                if (params.length == 1 && params[0] == MotionEvent.class
                        && method.getReturnType() == boolean.class) {
                    method.setAccessible(true);
                    return method;
                }
            }
        }
        return null;
    }

    static List<Method> findSeparateQsHostMethods(Class<?> qs, ClassLoader loader) {
        Class<?> exact = findClassOrNull(qs.getName() + "$SeparateQSHost", loader);
        List<Method> result = findBooleanZeroArgMethods(exact, "getNtIsFullCollapsed");
        if (!result.isEmpty()) return result;

        for (Class<?> inner : qs.getDeclaredClasses()) {
            result = findBooleanZeroArgMethods(inner, "getNtIsFullCollapsed");
            if (!result.isEmpty()) return result;
        }

        result = findBooleanZeroArgMethods(qs, "getNtIsFullCollapsed");
        if (!result.isEmpty()) return result;

        for (Class<?> current = qs; current != null && !isFrameworkBase(current);
                current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                Class<?> fieldType = field.getType();
                if (fieldType.isPrimitive() || isFrameworkBase(fieldType)) continue;
                result = findBooleanZeroArgMethods(fieldType, "getNtIsFullCollapsed");
                if (!result.isEmpty()) return result;
            }
        }

        Class<?> topLevel = findClassOrNull("com.oplus.systemui.separate.SeparateQSHost", loader);
        return findBooleanZeroArgMethods(topLevel, "getNtIsFullCollapsed");
    }

    private static List<Method> findBooleanZeroArgMethods(Class<?> type, String baseName) {
        List<Method> result = new ArrayList<>();
        if (type == null) return result;
        for (Method method : findZeroArgMethods(type, baseName, true)) {
            Class<?> ret = method.getReturnType();
            if (ret == boolean.class || ret == Boolean.class) {
                result.add(method);
            }
        }
        return result;
    }

    static Object defaultReturnValue(Class<?> returnType) {
        if (returnType == boolean.class) return false;
        if (returnType == byte.class) return (byte) 0;
        if (returnType == short.class) return (short) 0;
        if (returnType == int.class) return 0;
        if (returnType == long.class) return 0L;
        if (returnType == float.class) return 0f;
        if (returnType == double.class) return 0d;
        if (returnType == char.class) return '\0';
        return null;
    }

    static Field findFieldByNames(Class<?> type, String... names) {
        for (String name : names) {
            for (Class<?> current = type; current != null; current = current.getSuperclass()) {
                try {
                    Field field = current.getDeclaredField(name);
                    field.setAccessible(true);
                    return field;
                } catch (NoSuchFieldException ignored) {
                    // Private fields may belong to a superclass.
                }
            }
        }
        return null;
    }

    static Object findFieldValueByNameOrType(Object owner, Class<?> expectedType, String... names) {
        Field byName = findFieldByNames(owner.getClass(), names);
        if (byName != null) {
            Object value = readField(byName, owner);
            if (value != null && (expectedType == null || expectedType.isInstance(value))) {
                return value;
            }
        }
        if (expectedType == null) return null;
        Object matched = null;
        for (Class<?> current = owner.getClass(); current != null && !isFrameworkBase(current);
                current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                if (expectedType.isAssignableFrom(field.getType())
                        || field.getType().isAssignableFrom(expectedType)) {
                    field.setAccessible(true);
                    Object value = readField(field, owner);
                    if (expectedType.isInstance(value)) {
                        if (matched != null && matched != value) return null;
                        matched = value;
                    }
                }
            }
        }
        return matched;
    }

    static Object readField(Field field, Object owner) {
        try {
            return field.get(owner);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Cannot read " + field.getName(), error);
        }
    }

    static Object invokeMethod(Method method, Object target, Object... args) {
        try {
            return method.invoke(target, args);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Cannot call " + method.getName(), error);
        }
    }

    /** Matches a method whose parameters are any permutation of the required type slots. */
    static Method findMethodByPermutation(Class<?> type, String baseName, Class<?>... requiredTypes) {
        for (Class<?> current = type; current != null && !isFrameworkBase(current);
                current = current.getSuperclass()) {
            Method best = null;
            for (Method method : current.getDeclaredMethods()) {
                if (Modifier.isAbstract(method.getModifiers())
                        || !matchesMethodName(method.getName(), baseName)) {
                    continue;
                }
                Class<?>[] params = method.getParameterTypes();
                if (params.length != requiredTypes.length) continue;
                if (isExactOrder(params, requiredTypes)) {
                    method.setAccessible(true);
                    return method;
                }
                if (best == null && matchesMultiset(params, requiredTypes)) {
                    method.setAccessible(true);
                    best = method;
                }
            }
            if (best != null) return best;
        }
        return null;
    }

    private static boolean isExactOrder(Class<?>[] params, Class<?>[] expected) {
        for (int i = 0; i < params.length; i++) {
            if (!matchesSlot(params[i], expected[i])) return false;
        }
        return true;
    }

    private static boolean matchesMultiset(Class<?>[] params, Class<?>[] expected) {
        boolean[] used = new boolean[expected.length];
        for (Class<?> param : params) {
            int found = -1;
            for (int j = 0; j < expected.length; j++) {
                if (!used[j] && matchesSlot(param, expected[j])) {
                    found = j;
                    break;
                }
            }
            if (found < 0) return false;
            used[found] = true;
        }
        return true;
    }

    /** {@code Object.class} acts as a wildcard matching any non-primitive reference parameter. */
    private static boolean matchesSlot(Class<?> actual, Class<?> expected) {
        if (expected == Object.class) return !actual.isPrimitive();
        return actual == expected;
    }

    static Object[] packPermutedArgs(Method method, Class<?>[] slotTypes, Object[] slotValues) {
        Class<?>[] params = method.getParameterTypes();
        Object[] packed = new Object[params.length];
        boolean[] used = new boolean[slotTypes.length];
        for (int i = 0; i < params.length; i++) {
            for (int j = 0; j < slotTypes.length; j++) {
                if (!used[j] && matchesSlot(params[i], slotTypes[j])) {
                    packed[i] = slotValues[j];
                    used[j] = true;
                    break;
                }
            }
        }
        return packed;
    }

    static Method resolveExpandMethod(Class<?> type, String baseName) {
        Method m = findMethodByPermutation(type, baseName, boolean.class);
        if (m != null) return m;
        m = findMethodByPermutation(type, baseName);
        if (m != null) return m;
        m = findMethodByPermutation(type, baseName, boolean.class, Object.class);
        if (m != null || !baseName.equals("expandQSPanel")) return m;
        return findMethodByPermutation(type, baseName, boolean.class, boolean.class);
    }

    static Method resolveCollapseNotificationMethod(Class<?> type) {
        Method m = findMethodByPermutation(type, "collapse", boolean.class, float.class, String.class);
        if (m != null) return m;
        m = findMethodByPermutation(type, "collapse", boolean.class, float.class);
        if (m != null) return m;
        return findMethodByPermutation(type, "collapse", boolean.class);
    }

    static Method resolveCollapseQsMethod(Class<?> type) {
        Class<?>[][] candidates = {
                {boolean.class, boolean.class, boolean.class, Object.class},
                {boolean.class, boolean.class, boolean.class},
                {boolean.class, boolean.class, Object.class},
                {boolean.class, boolean.class},
                {boolean.class, Object.class},
                {boolean.class},
                {}
        };
        for (Class<?>[] pattern : candidates) {
            Method m = findMethodByPermutation(type, "collapseQSPanel", pattern);
            if (m != null) return m;
        }
        return null;
    }

    static Object[] packCollapseQsArgs(Method method, boolean animate) {
        Class<?>[] params = method.getParameterTypes();
        Object[] args = new Object[params.length];
        int boolIdx = 0;
        for (int i = 0; i < params.length; i++) {
            if (params[i] == boolean.class) {
                args[i] = (boolIdx == 0) ? animate : (boolIdx == 1);
                boolIdx++;
            } else {
                args[i] = null;
            }
        }
        return args;
    }

    static Method resolveGetChildAtPositionMethod(Class<?> type) {
        // Prefer the R8-reordered ColorOS signature first, then any permutation of (2 floats,
        // 2 booleans) including standard AOSP (float, float, boolean, boolean), then (float, float).
        Method m = findMethodByPermutation(type, "getChildAtPosition",
                float.class, boolean.class, boolean.class, float.class);
        if (m != null) return m;
        return findMethodByPermutation(type, "getChildAtPosition", float.class, float.class);
    }

    static Object[] packGetChildAtPositionArgs(Method method, float x, float y) {
        Class<?>[] params = method.getParameterTypes();
        Object[] args = new Object[params.length];
        int floatIdx = 0;
        for (int i = 0; i < params.length; i++) {
            if (params[i] == float.class) {
                args[i] = (floatIdx == 0) ? x : y;
                floatIdx++;
            } else if (params[i] == boolean.class) {
                args[i] = false;
            }
        }
        return args;
    }

    static Method findTransitionAlphaMethod(Class<?> viewClass) {
        for (Class<?> current = viewClass; current != null; current = current.getSuperclass()) {
            try {
                Method m = current.getDeclaredMethod("setTransitionAlpha", float.class);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                // Walk up to android.view.View.
            }
        }
        return null;
    }

    static View findView(View root, String name) {
        if (root == null) return null;
        int id = root.getResources().getIdentifier(name, "id", "com.android.systemui");
        if (id == 0) {
            String pkg = root.getContext().getPackageName();
            if (!"com.android.systemui".equals(pkg)) {
                id = root.getResources().getIdentifier(name, "id", pkg);
            }
        }
        return id == 0 ? null : root.findViewById(id);
    }
}
