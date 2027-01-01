package io.github.ffdvdgd.oneshade;

import android.app.KeyguardManager;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Build;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

import static io.github.ffdvdgd.oneshade.SystemUiCompat.*;

/** Uses the real Oplus notification and QS controllers, without copying notifications. */
public final class DualShadeHook extends XposedModule {
    private static final String TAG = "OneShade";
    private static final String PAGER_VIEW = "com.oplus.systemui.separate.OplusPanelViewPager";
    private static final String PAGER = PAGER_VIEW + "Controller";
    private static final String NOTIFICATION = "com.android.systemui.shade.NotificationPanelViewController";
    private static final String SEPARATE_QS = "com.oplus.systemui.separate.OplusSeparateQSManager";
    private static final String[] QS_ANIMATOR_CANDIDATES = {
            "com.oplus.systemui.plugins.qs.animator.QSPanelAnimatorManager",
            "com.oplus.systemui.qs.animator.QSPanelAnimatorManager",
            "com.oplus.systemui.separate.animator.QSPanelAnimatorManager"
    };
    private static final String[] QS_COLUMN_FALLBACK_IDS = {
            "qs_panel_container",
            "oplus_qs_container",
            "separate_qs_container",
            "quick_settings_panel",
            "qs_container",
            "tile_layout"
    };
    private final List<XposedInterface.HookHandle> hooks = new ArrayList<>();
    private DualShade shade;
    private boolean notifFlingHooked;
    private boolean qsFlingHooked;
    private boolean earlyDragDisabled;

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!"com.android.systemui".equals(param.getPackageName())) {
            return;
        }
        try {
            ClassLoader loader = param.getClassLoader();
            Class<?> pager = findClassOrNull(PAGER, loader);
            Class<?> notification = findClassOrNull(NOTIFICATION, loader);
            Class<?> qs = findClassOrNull(SEPARATE_QS, loader);
            if (pager == null || notification == null || qs == null) {
                log("Separate shade APIs not found on " + Build.MODEL + " (API "
                        + Build.VERSION.SDK_INT + "); module inactive");
                return;
            }
            Class<?> pagerView = findClassOrNull(PAGER_VIEW, loader);
            Method dispatch = findTouchMethod(pagerView, "dispatchTouchEvent");
            boolean direct = dispatch != null && dispatch.getDeclaringClass() == pagerView;
            Class<?> touch = direct ? pagerView : findTouchHandlerClass(pager, loader);
            if (touch == null) {
                warn("Pager touch entry not found on " + Build.MODEL + "; module inactive");
                return;
            }

            // 1. Attach after pager onInit completes.
            List<Method> initMethods = findZeroArgMethods(pager, "onInit", true);
            if (initMethods.isEmpty()) {
                throw new NoSuchMethodError(pager.getName() + "#onInit()");
            }
            for (Method method : initMethods) {
                boolean inherited = method.getDeclaringClass() != pager;
                installHook(method, chain -> {
                    Object result = chain.proceed();
                    if (inherited && !pager.isInstance(chain.getThisObject())) return result;
                    try {
                        DualShade previous = shade;
                        if (previous != null) previous.dispose();
                        shade = new DualShade(chain.getThisObject(), notification, qs);
                        log("Attached to SystemUI " + shade.systemUiVersion() + " on "
                                + Build.MODEL + " (API " + Build.VERSION.SDK_INT + ")");
                    } catch (Throwable error) {
                        fail(error);
                    }
                    return result;
                });
            }

            // 2. Native expansion progress callbacks (required).
            hookExpansion(pager, "updateQSExpandFraction", true);
            hookExpansion(pager, "updateNotifyExpandFraction", false);

            // 3. Native notification fling (best-effort with collapse / end-motion fallback).
            notifFlingHooked = hookNotificationFling(notification);
            if (!notifFlingHooked) {
                warn("NotificationPanelViewController#fling not matched; using fallback collapse sync");
            }

            // 4. Native QS animator fling + optional early upward-drag collapse sync.
            Class<?> qsAnimator = findFirstClass(QS_ANIMATOR_CANDIDATES, loader);
            if (qsAnimator != null) {
                qsFlingHooked = hookQsFling(qsAnimator);
                hookQsEarlyTouchMove(qsAnimator);
            }
            if (!qsFlingHooked) {
                warn("QSPanelAnimatorManager#onFling not matched; using fallback QS collapse sync");
            }

            // 5. Gesture completion overlap-collapse suppression (+ fallback fling sync).
            hookEndMotionEvent(pager, "notifySeparateQSEndMotionEvent", true);
            hookEndMotionEvent(pager, "notifyNTEndMotionEvent", false);

            // 6. Suppress mutual overlap-collapse only inside expansion/end-motion callbacks.
            int notifGuardCount = hookCollapseGuard(notification, "collapseNotifPanelWithoutAnimate", false);
            int qsGuardCount = hookCollapseGuard(qs, "collapseQSPanel", true);
            if (notifGuardCount == 0 && qsGuardCount == 0) {
                throw new NoSuchMethodError("Neither collapseNotifPanelWithoutAnimate nor collapseQSPanel found");
            }
            if (!notifFlingHooked) {
                hookNotificationCollapseFallback(notification);
            }

            // 7. Route initial top-edge pull-down through notifications when available.
            hookDownOnQsArea(pager);

            // 8. Allow QS tile taps while notifications remain expanded.
            hookSeparateQsHost(qs, loader);

            // 9. Keep dual-shade layout synced across visibility changes (matches R8 $N suffixes).
            hookVisibilityRefresh(notification);

            // 10. Prevent pager from fading out notification panel during dual-shade.
            hookNotificationPanelAlpha(pager);

            // 11. Route before the pager chooses the topmost page or feeds its swipe detector.
            if (direct) {
                installHook(dispatch, chain -> {
                    DualShade current = shade;
                    if (current == null || chain.getThisObject() != current.pagerView) {
                        return chain.proceed();
                    }
                    MotionEvent event = (MotionEvent) chain.getArg(0);
                    if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                        current.routingTouch = current.dualVisible && current.active();
                    }
                    return handleTouch(chain, current, event);
                });
            } else {
                hookTouchHandler(touch);
            }

            log("Hooks installed on " + Build.MODEL + " (API " + Build.VERSION.SDK_INT + "); API="
                    + getApiVersion() + "; framework=" + getFrameworkVersion()
                    + "; count=" + hooks.size() + "; touch=" + touch.getName());
        } catch (Throwable error) {
            fail(error);
        }
    }

    private void installHook(Method method, XposedInterface.Hooker hooker) {
        hooks.add(hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(hooker));
    }

    private void hookExpansion(Class<?> pager, String name, boolean qs) {
        int count = 0;
        for (Method method : findMethods(pager, name, true)) {
            int fractionIndex = findParamIndex(method, float.class, 0);
            if (fractionIndex < 0) continue;
            boolean inherited = method.getDeclaringClass() != pager;
            installHook(method, chain -> {
                if (inherited && !pager.isInstance(chain.getThisObject())) return chain.proceed();
                DualShade current = shade;
                boolean entered = current != null && current.active();
                if (entered) current.expansionCallbackDepth++;
                try {
                    return chain.proceed();
                } finally {
                    if (entered) {
                        current.expansionCallbackDepth--;
                        try {
                            current.onExpansion(qs, (float) chain.getArg(fractionIndex));
                        } catch (Throwable error) {
                            fail(error);
                        }
                    }
                }
            });
            count++;
        }
        if (count == 0) throw new NoSuchMethodError(pager.getName() + "#" + name + "(float)");
    }

    private boolean hookNotificationFling(Class<?> notification) {
        int count = 0;
        for (Method method : findMethods(notification, "fling", true)) {
            int expandIndex = findNotificationFlingExpandIndex(method);
            if (expandIndex < 0) continue;
            boolean inherited = method.getDeclaringClass() != notification;
            installHook(method, chain -> {
                if (inherited && !notification.isInstance(chain.getThisObject())) {
                    return chain.proceed();
                }
                DualShade current = shade;
                if (current != null && current.active()) {
                    try {
                        boolean expand = (boolean) chain.getArg(expandIndex);
                        if (current.openingDualTouch) {
                            current.openingNotifFlingFired = true;
                            if (current.openingQsFlingDecided
                                    && expand != current.openingQsFlingExpand) {
                                Object[] args = chain.getArgs().toArray();
                                args[expandIndex] = current.openingQsFlingExpand;
                                return chain.proceed(args);
                            }
                            return chain.proceed();
                        }
                        current.onFling(false, expand);
                    } catch (Throwable error) {
                        fail(error);
                    }
                }
                return chain.proceed();
            });
            count++;
        }
        return count > 0;
    }

    private void hookNotificationCollapseFallback(Class<?> notification) {
        for (Method method : findMethods(notification, "collapse", true)) {
            boolean inherited = method.getDeclaringClass() != notification;
            installHook(method, chain -> {
                if (inherited && !notification.isInstance(chain.getThisObject())) {
                    return chain.proceed();
                }
                DualShade current = shade;
                if (current != null && !notifFlingHooked && current.dualVisible
                        && !current.closing && !current.syncing && current.active()) {
                    try {
                        current.onFling(false, false);
                    } catch (Throwable error) {
                        fail(error);
                    }
                }
                return chain.proceed();
            });
        }
    }

    private boolean hookQsFling(Class<?> qsAnimator) {
        int count = 0;
        for (Method method : findMethods(qsAnimator, "onFling", true)) {
            int expandIndex = findParamIndex(method, boolean.class, 1);
            if (expandIndex < 0) continue;
            boolean inherited = method.getDeclaringClass() != qsAnimator;
            installHook(method, chain -> {
                if (inherited && !qsAnimator.isInstance(chain.getThisObject())) {
                    return chain.proceed();
                }
                DualShade current = shade;
                if (current != null && current.active()) {
                    try {
                        boolean expand = (boolean) chain.getArg(expandIndex);
                        if (current.openingDualTouch) {
                            current.openingQsFlingDecided = true;
                            current.openingQsFlingExpand = expand;
                            if (expand) {
                                current.dualVisible = true;
                                current.closing = false;
                                current.leader = 2;
                            } else if (current.dualVisible) {
                                current.closing = true;
                            }
                        } else {
                            current.onFling(true, expand);
                        }
                    } catch (Throwable error) {
                        fail(error);
                    }
                }
                return chain.proceed();
            });
            count++;
        }
        return count > 0;
    }

    private void hookQsEarlyTouchMove(Class<?> qsAnimator) {
        Method thresholdMethod = findZeroArgReturning(qsAnimator, "getDefaultSettingEngine",
                float.class, Float.class);
        if (thresholdMethod == null) {
            warn("QSPanelAnimatorManager#getDefaultSettingEngine not found; early upward-drag sync disabled");
            return;
        }
        int count = 0;
        for (Method method : findMethods(qsAnimator, "onTouchMove", true)) {
            int[] indices = findEarlyTouchMoveIndices(method);
            if (indices == null) continue;
            int targetIndex = indices[0];
            int flagIndex = indices[1];
            boolean inherited = method.getDeclaringClass() != qsAnimator;
            installHook(method, chain -> {
                if (inherited && !qsAnimator.isInstance(chain.getThisObject())) {
                    return chain.proceed();
                }
                DualShade current = shade;
                if (!earlyDragDisabled && current != null && current.dispatchingQs
                        && current.dualVisible) {
                    try {
                        // This is a touch target, not an animated spring output. Start the other
                        // native collapse on the upward drag, rather than waiting for ACTION_UP.
                        Object threshold = thresholdMethod.invoke(chain.getThisObject());
                        if (threshold instanceof Number
                                && !(boolean) chain.getArg(flagIndex)
                                && (float) chain.getArg(targetIndex) < ((Number) threshold).floatValue()) {
                            current.onFling(true, false);
                        }
                    } catch (Throwable error) {
                        earlyDragDisabled = true;
                        warn("Disabling early upward-drag sync after error: " + error);
                    }
                }
                return chain.proceed();
            });
            count++;
        }
        if (count == 0) {
            warn("QSPanelAnimatorManager#onTouchMove not matched; early upward-drag sync disabled");
        }
    }

    private void hookEndMotionEvent(Class<?> pager, String name, boolean qs) {
        int count = 0;
        for (Method method : findMethods(pager, name, true)) {
            int expandIndex = findParamIndex(method, boolean.class, 1);
            if (expandIndex < 0) continue;
            boolean inherited = method.getDeclaringClass() != pager;
            installHook(method, chain -> {
                if (inherited && !pager.isInstance(chain.getThisObject())) return chain.proceed();
                // Gesture completion contains a second, independent overlap-collapse policy.
                DualShade current = shade;
                boolean expand = (boolean) chain.getArg(expandIndex);
                boolean active = current != null && current.active();
                boolean entered = active && expand;
                if (entered) current.expansionCallbackDepth++;
                try {
                    if (active && !expand && (qs ? !qsFlingHooked : !notifFlingHooked)) {
                        try {
                            current.onFling(qs, false);
                        } catch (Throwable error) {
                            fail(error);
                        }
                    }
                    return chain.proceed();
                } finally {
                    if (entered) current.expansionCallbackDepth--;
                }
            });
            count++;
        }
        if (count == 0) {
            warn(pager.getName() + "#" + name + " not matched");
        }
    }

    private int hookCollapseGuard(Class<?> owner, String name, boolean qs) {
        int count = 0;
        for (Method method : findMethods(owner, name, true)) {
            boolean inherited = method.getDeclaringClass() != owner;
            Object suppressedReturn = defaultReturnValue(method.getReturnType());
            installHook(method, chain -> {
                if (inherited && !owner.isInstance(chain.getThisObject())) return chain.proceed();
                DualShade current = shade;
                if (current != null && current.active()) {
                    if (current.expansionCallbackDepth > 0 || current.openingDualTouch
                            || (current.syncing && !current.closing)) {
                        return suppressedReturn;
                    }
                    if (qs && !qsFlingHooked && current.dualVisible
                            && !current.closing && !current.syncing) {
                        try {
                            current.onFling(true, false);
                        } catch (Throwable error) {
                            fail(error);
                        }
                    }
                }
                return chain.proceed();
            });
            count++;
        }
        if (count == 0) {
            warn(owner.getName() + "#" + name + " not matched");
        }
        return count;
    }

    private void hookDownOnQsArea(Class<?> pager) {
        int count = 0;
        for (Method method : findMethods(pager, "getDownOnQsArea", true)) {
            Class<?> ret = method.getReturnType();
            if (ret != boolean.class && ret != Boolean.class) continue;
            boolean inherited = method.getDeclaringClass() != pager;
            installHook(method, chain -> {
                if (inherited && !pager.isInstance(chain.getThisObject())) return chain.proceed();
                // Open either side through QS so QS's unshifted seamless status bar handles
                // the top-bar transition continuously while notifications expand alongside it.
                // New gestures in an already open shade are routed directly to their pane below.
                return shade != null && shade.active() ? true : chain.proceed();
            });
            count++;
        }
        if (count == 0) {
            warn(pager.getName() + "#getDownOnQsArea not matched");
        }
    }

    private void hookSeparateQsHost(Class<?> qs, ClassLoader loader) {
        List<Method> targets = findSeparateQsHostMethods(qs, loader);
        if (targets.isEmpty()) {
            warn("SeparateQSHost#getNtIsFullCollapsed not found; QS tile tap exemption unavailable");
            return;
        }
        for (Method method : targets) {
            installHook(method, chain -> {
                // QS otherwise intercepts drags/tile taps whenever notifications are expanded.
                DualShade current = shade;
                if (current != null && (current.dualVisible || current.openingDualTouch)
                        && current.active()) {
                    return true;
                }
                return chain.proceed();
            });
        }
    }

    private void hookVisibilityRefresh(Class<?> notification) {
        List<Method> targets = findZeroArgMethods(notification, "updateVisibility", true);
        if (targets.isEmpty()) {
            targets = findMethods(notification, "updateVisibility", true);
        }
        if (targets.isEmpty()) {
            warn(notification.getName() + "#updateVisibility not matched");
            return;
        }
        for (Method method : targets) {
            boolean inherited = method.getDeclaringClass() != notification;
            installHook(method, chain -> {
                Object result = chain.proceed();
                if ((!inherited || notification.isInstance(chain.getThisObject())) && shade != null) {
                    shade.refreshSafely();
                }
                return result;
            });
        }
    }

    private void hookNotificationPanelAlpha(Class<?> pager) {
        int count = 0;
        for (Method method : findMethods(pager, "updateNotificationPanelAlpha", true)) {
            int alphaIndex = findParamIndex(method, float.class, 1);
            if (alphaIndex < 0) continue;
            boolean inherited = method.getDeclaringClass() != pager;
            installHook(method, chain -> {
                if (inherited && !pager.isInstance(chain.getThisObject())) return chain.proceed();
                DualShade current = shade;
                if (current != null && (current.dualVisible || current.openingDualTouch)
                        && current.active()) {
                    Object[] args = chain.getArgs().toArray();
                    args[alphaIndex] = 1f;
                    return chain.proceed(args);
                }
                return chain.proceed();
            });
            count++;
        }
        if (count == 0) {
            warn(pager.getName() + "#updateNotificationPanelAlpha not matched");
        }
    }

    private void hookTouchHandler(Class<?> touch) {
        Method intercept = findTouchMethod(touch, "onInterceptTouchEvent");
        Method onTouch = findTouchMethod(touch, "onTouchEvent");
        if (intercept == null || onTouch == null) {
            throw new NoSuchMethodError(touch.getName() + " touch handler methods missing");
        }
        boolean interceptInherited = intercept.getDeclaringClass() != touch;
        installHook(intercept, chain -> {
            if (interceptInherited && !touch.isInstance(chain.getThisObject())) {
                return chain.proceed();
            }
            // Both native page roots cover the screen, even where they draw nothing.
            // Let our touch handler choose the pane instead of the topmost page root.
            DualShade current = shade;
            if (current != null) {
                try {
                    if (((MotionEvent) chain.getArg(0)).getActionMasked() == MotionEvent.ACTION_DOWN) {
                        // Finish the opening gesture natively before routing new gestures.
                        current.routingTouch = current.dualVisible && current.active();
                    }
                    if (current.routingTouch && current.active()) return true;
                } catch (Throwable error) {
                    fail(error);
                }
            }
            return chain.proceed();
        });
        boolean onTouchInherited = onTouch.getDeclaringClass() != touch;
        installHook(onTouch, chain -> {
            if (onTouchInherited && !touch.isInstance(chain.getThisObject())) {
                return chain.proceed();
            }
            return handleTouch(chain, shade, (MotionEvent) chain.getArg(0));
        });
    }

    private Object handleTouch(XposedInterface.Chain chain, DualShade current, MotionEvent event)
            throws Throwable {
        if (current == null || !current.active()) return chain.proceed();
        if (!current.routingTouch) return current.handleOpeningTouch(chain, event);
        try {
            return current.dispatch(event);
        } catch (Throwable error) {
            fail(error);
        } finally {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                current.routingTouch = false;
            }
        }
        return chain.proceed();
    }

    private void fail(Throwable error) {
        log(Log.getStackTraceString(error));
        DualShade current = shade;
        shade = null;
        for (XposedInterface.HookHandle handle : hooks) handle.unhook();
        hooks.clear();
        if (current != null) {
            current.dispose();
        }
    }

    private void log(String message) {
        Log.i(TAG, message);
        log(Log.INFO, TAG, message);
    }

    private void warn(String message) {
        Log.w(TAG, message);
        log(Log.WARN, TAG, message);
    }

    private static final class SeparateStateBinding {
        final Field field;
        final Method getter;

        SeparateStateBinding(Field field, Method getter) {
            this.field = field;
            this.getter = getter;
        }
    }

    private static final class HiddenView {
        final View view;
        final int originalVisibility;
        boolean attached;

        HiddenView(View view) {
            this.view = view;
            this.originalVisibility = view.getVisibility();
            this.attached = view.isAttachedToWindow();
        }

        boolean isDetachedAfterAttach() {
            if (view.isAttachedToWindow()) {
                attached = true;
                return false;
            }
            return attached;
        }

        void hide() {
            if (view.getVisibility() != View.INVISIBLE) {
                view.setVisibility(View.INVISIBLE);
            }
        }

        void restore() {
            view.setVisibility(originalVisibility);
        }
    }

    private static final class CounterTranslatedView {
        final View view;
        final float originalTranslationX;
        boolean attached;

        CounterTranslatedView(View view) {
            this.view = view;
            this.originalTranslationX = view.getTranslationX();
            this.attached = view.isAttachedToWindow();
        }

        boolean isDetachedAfterAttach() {
            if (view.isAttachedToWindow()) {
                attached = true;
                return false;
            }
            return attached;
        }

        void apply(float parentDeltaX) {
            view.setTranslationX(originalTranslationX - parentDeltaX);
        }

        void restore() {
            view.setTranslationX(originalTranslationX);
        }
    }

    private final class DualShade {
        private final Object controller;
        private final Object notificationController;
        private final Object qsManager;
        private final View notificationView;
        private final View content;
        private final View stack;
        private final View pagerView;
        private final Class<?> notificationRow;
        private final float originalTranslation;
        private final View.OnLayoutChangeListener layoutListener;

        // Cached reflection handles resolved once per SystemUI pager instance.
        private final Field qsPanelViewField;
        private final Method qsPanelViewGetter;
        private final Object qsPanelViewOwner;
        private final Method keyguardVisibleMethod;
        private final Object keyguardVisibleOwner;
        private final Field barStateField;
        private final KeyguardManager keyguardManager;
        private final Field separateStateField;
        private Method separateStateGetter;
        private Method separateStateValueMethod;
        private final Field instantExpandingField;
        private final Method instantExpandingMethod;
        private final Method expandNotificationMethod;
        private final Method collapseNotificationMethod;
        private final Method collapseNotifWithoutAnimMethod;
        private final Method expandQsMethod;
        private final Method collapseQsMethod;
        private final Method qsDispatchTouchMethod;
        private final Method getChildAtPositionMethod;
        private final Method transitionAlphaMethod;

        private HiddenView duplicateIcons;
        private final List<HiddenView> duplicateRightClocks = new ArrayList<>();
        private final List<HiddenView> duplicateRightCarriers = new ArrayList<>();
        private final List<HiddenView> duplicateFakeStatusFrames = new ArrayList<>();
        private final List<CounterTranslatedView> counterTranslatedStatusViews = new ArrayList<>();
        private boolean simpleFakeStatusAttached;
        private boolean keyguardHeaderAttached;
        private int leader; // 0: closed, 1: notifications, 2: QS
        private int expansionCallbackDepth;
        private float notifyFraction;
        private float qsFraction;
        private boolean syncing;
        private boolean closing;
        private boolean dualVisible;
        private boolean touchOnQs;
        private boolean routingTouch;
        private boolean dispatchingQs;
        private boolean openingDualTouch;
        private boolean openingQsFlingDecided;
        private boolean openingQsFlingExpand;
        private boolean openingNotifFlingFired;
        private long lastOpeningDownTime = -1L;
        private boolean disabled;
        private boolean loggedMissingRightColumn;

        DualShade(Object controller, Class<?> notificationClass, Class<?> qsClass) {
            this.controller = controller;
            pagerView = resolvePagerView(controller);
            notificationController = findFieldValueByNameOrType(controller, notificationClass,
                    "notificationPanelViewController", "mNotificationPanelViewController");
            qsManager = findFieldValueByNameOrType(controller, qsClass,
                    "separateQSManager", "mSeparateQSManager");
            if (pagerView == null || notificationController == null || qsManager == null) {
                throw new IllegalStateException("Core SystemUI controllers missing");
            }

            notificationView = resolveNotificationView(controller, notificationController);
            if (notificationView == null) {
                throw new IllegalStateException("NotificationPanelView missing");
            }
            stack = findView(notificationView, "notification_stack_scroller");
            View resolvedContent = findView(notificationView, "notification_container_parent");
            if (resolvedContent == null && stack != null
                    && stack.getParent() instanceof View && stack.getParent() != notificationView) {
                resolvedContent = (View) stack.getParent();
                warn("notification_container_parent missing; using stack parent view");
            }
            content = resolvedContent;
            if (content == null || stack == null) {
                throw new IllegalStateException("Notification views missing");
            }
            notificationRow = findClassOrNull(
                    "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow",
                    notificationView.getClass().getClassLoader());

            // Resolve qsPanelView accessor dynamically (the view may be inflated after onInit).
            Field qsField = findFieldByNames(controller.getClass(),
                    "qsPanelView", "mQsPanelView", "qsView", "mQsView");
            Method qsGetter = null;
            Object qsOwner = controller;
            if (qsField == null) {
                qsGetter = findZeroArgReturning(controller.getClass(), "getQsPanelView", View.class);
                if (qsGetter == null) {
                    qsGetter = findZeroArgReturning(controller.getClass(), "getQSPanelView", View.class);
                }
            }
            if (qsField == null && qsGetter == null) {
                qsOwner = qsManager;
                qsField = findFieldByNames(qsManager.getClass(),
                        "qsPanelView", "mQsPanelView", "mView");
                if (qsField == null) {
                    qsGetter = findZeroArgReturning(qsManager.getClass(), "getQsPanelView", View.class);
                }
            }
            qsPanelViewField = qsField;
            qsPanelViewGetter = qsGetter;
            qsPanelViewOwner = qsOwner;

            // Resolve keyguard visibility detector with multi-tier fallback.
            Method kgMethod = findZeroArgReturning(controller.getClass(), "isKeyguardVisible",
                    boolean.class, Boolean.class);
            Object kgOwner = controller;
            Field barField = null;
            KeyguardManager kgManager = null;
            if (kgMethod == null) {
                kgMethod = findZeroArgReturning(notificationController.getClass(), "isKeyguardShowing",
                        boolean.class, Boolean.class);
                if (kgMethod == null) {
                    kgMethod = findZeroArgReturning(notificationController.getClass(), "isOnKeyguard",
                            boolean.class, Boolean.class);
                }
                if (kgMethod != null) {
                    kgOwner = notificationController;
                    warn("isKeyguardVisible not found on pager; using " + kgMethod.getName());
                } else {
                    barField = findFieldByNames(notificationController.getClass(), "mBarState");
                    if (barField != null && barField.getType() == int.class) {
                        warn("isKeyguardVisible not found; falling back to mBarState");
                    } else {
                        barField = null;
                        kgManager = pagerView.getContext().getSystemService(KeyguardManager.class);
                        warn("isKeyguardVisible not found; falling back to KeyguardManager");
                    }
                }
            }
            keyguardVisibleMethod = kgMethod;
            keyguardVisibleOwner = kgOwner;
            barStateField = barField;
            keyguardManager = kgManager;

            // Resolve separate-mode state detector (supports both eager and post-onInit fields).
            SeparateStateBinding separateState = resolveSeparateModeAccessor(controller);
            if (separateState == null) {
                throw new IllegalStateException("Separate notification/QS state accessor missing");
            }
            separateStateField = separateState.field;
            separateStateGetter = separateState.getter;

            // Optional instant-expanding guard.
            Field instField = findFieldByNames(notificationController.getClass(), "mInstantExpanding");
            instantExpandingField = (instField != null && instField.getType() == boolean.class)
                    ? instField : null;
            instantExpandingMethod = (instantExpandingField == null)
                    ? findZeroArgReturning(notificationController.getClass(), "isInstantExpanding",
                            boolean.class, Boolean.class)
                    : null;

            // Resolve expand / collapse / dispatch methods dynamically across R8 / ColorOS versions.
            expandNotificationMethod = resolveExpandMethod(notificationController.getClass(), "expand");
            collapseNotificationMethod = resolveCollapseNotificationMethod(notificationController.getClass());
            collapseNotifWithoutAnimMethod = resolveCollapseNotifWithoutAnim(notificationController.getClass());
            expandQsMethod = resolveExpandMethod(qsManager.getClass(), "expandQSPanel");
            collapseQsMethod = resolveCollapseQsMethod(qsManager.getClass());
            if (expandNotificationMethod == null || collapseNotificationMethod == null
                    || expandQsMethod == null || collapseQsMethod == null) {
                throw new IllegalStateException("Native expand/collapse entrypoints missing");
            }
            qsDispatchTouchMethod = findTouchMethod(qsManager.getClass(), "dispatchTouchEvent");
            getChildAtPositionMethod = resolveGetChildAtPositionMethod(stack.getClass());
            transitionAlphaMethod = findTransitionAlphaMethod(View.class);

            originalTranslation = content.getTranslationX();
            layoutListener = (v, l, t, r, b, ol, ot, or, ob) -> refreshSafely();
            content.addOnLayoutChangeListener(layoutListener);
        }

        private View resolvePagerView(Object pagerController) {
            Field mView = findFieldByNames(pagerController.getClass(), "mView");
            if (mView != null) {
                Object v = readField(mView, pagerController);
                if (v instanceof View) return (View) v;
            }
            Method getView = findZeroArgReturning(pagerController.getClass(), "getView", View.class);
            if (getView != null) {
                Object v = invokeMethod(getView, pagerController);
                if (v instanceof View) return (View) v;
            }
            return null;
        }

        private View resolveNotificationView(Object pagerController, Object notifCtrl) {
            Field f = findFieldByNames(pagerController.getClass(),
                    "notificationPanelView", "mNotificationPanelView");
            if (f != null) {
                Object v = readField(f, pagerController);
                if (v instanceof View) return (View) v;
            }
            Field mView = findFieldByNames(notifCtrl.getClass(), "mView");
            if (mView != null) {
                Object v = readField(mView, notifCtrl);
                if (v instanceof View) return (View) v;
            }
            return null;
        }

        private SeparateStateBinding resolveSeparateModeAccessor(Object pagerController) {
            String[] getterNames = {
                    "getEnableSeparateNotificationAndQS",
                    "isEnableSeparateNotificationAndQS"
            };
            Field named = findFieldByNames(pagerController.getClass(),
                    "separateNotificationAndQSState", "mSeparateNotificationAndQSState",
                    "panelModeRepository");
            if (named != null) {
                Object holder = readField(named, pagerController);
                Method getter = holder != null
                        ? findFirstZeroArg(holder.getClass(), getterNames)
                        : findFirstZeroArg(named.getType(), getterNames);
                if (getter != null || holder == null) {
                    return new SeparateStateBinding(named, getter);
                }
            }
            for (Class<?> current = pagerController.getClass();
                    current != null && !isFrameworkBase(current);
                    current = current.getSuperclass()) {
                for (Field field : current.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object holder = readField(field, pagerController);
                    Method getter = holder != null
                            ? findFirstZeroArg(holder.getClass(), getterNames)
                            : findFirstZeroArg(field.getType(), getterNames);
                    if (getter != null) return new SeparateStateBinding(field, getter);
                }
            }
            Method direct = findFirstZeroArg(pagerController.getClass(), getterNames);
            if (direct != null) return new SeparateStateBinding(null, direct);
            return null;
        }

        private Method findFirstZeroArg(Class<?> type, String... baseNames) {
            if (type == null || type.isPrimitive() || isFrameworkBase(type)) return null;
            for (String base : baseNames) {
                Method m = findZeroArgReturning(type, base);
                if (m != null) return m;
            }
            return null;
        }

        private Method resolveCollapseNotifWithoutAnim(Class<?> type) {
            Method m = findZeroArgReturning(type, "collapseNotifPanelWithoutAnimate");
            if (m != null) return m;
            return findZeroArgReturning(type, "instantCollapse");
        }

        String systemUiVersion() {
            try {
                return String.valueOf(pagerView.getContext().getPackageManager()
                        .getPackageInfo("com.android.systemui", 0).getLongVersionCode());
            } catch (Throwable ignored) {
                return "unknown";
            }
        }

        View getQsPanelView() {
            Object v = null;
            if (qsPanelViewField != null) {
                v = readField(qsPanelViewField, qsPanelViewOwner);
            } else if (qsPanelViewGetter != null) {
                v = invokeMethod(qsPanelViewGetter, qsPanelViewOwner);
            }
            return v instanceof View ? (View) v : null;
        }

        boolean isKeyguardVisible() {
            if (keyguardVisibleMethod != null) {
                return Boolean.TRUE.equals(invokeMethod(keyguardVisibleMethod, keyguardVisibleOwner));
            }
            if (barStateField != null) {
                return ((Integer) readField(barStateField, notificationController)) != 0;
            }
            return keyguardManager != null && keyguardManager.isKeyguardLocked();
        }

        boolean isSeparateModeEnabled() {
            Object holder = separateStateField != null
                    ? readField(separateStateField, controller)
                    : controller;
            if (holder == null) return false;
            Method getter = separateStateGetter;
            if (getter == null || !getter.getDeclaringClass().isInstance(holder)) {
                getter = findFirstZeroArg(holder.getClass(),
                        "getEnableSeparateNotificationAndQS",
                        "isEnableSeparateNotificationAndQS");
                if (getter == null) {
                    throw new IllegalStateException("Separate mode getter missing on "
                            + holder.getClass().getName());
                }
                separateStateGetter = getter;
            }
            Object state = invokeMethod(getter, holder);
            if (state instanceof Boolean) return (Boolean) state;
            if (state == null) return false;
            Method getValue = separateStateValueMethod;
            if (getValue == null || !getValue.getDeclaringClass().isInstance(state)) {
                getValue = findZeroArgReturning(state.getClass(), "getValue");
                if (getValue == null) {
                    throw new IllegalStateException("Cannot read separate mode value from "
                            + state.getClass().getName());
                }
                separateStateValueMethod = getValue;
            }
            return Boolean.TRUE.equals(invokeMethod(getValue, state));
        }

        boolean isInstantExpanding() {
            if (instantExpandingField != null) {
                return Boolean.TRUE.equals(readField(instantExpandingField, notificationController));
            }
            if (instantExpandingMethod != null) {
                return Boolean.TRUE.equals(invokeMethod(instantExpandingMethod, notificationController));
            }
            return false;
        }

        void expandNotification() {
            invokeExpand(expandNotificationMethod, notificationController);
        }

        void collapseNotification() {
            Class<?>[] params = collapseNotificationMethod.getParameterTypes();
            if (params.length == 3) {
                Object[] args = packPermutedArgs(collapseNotificationMethod,
                        new Class<?>[]{boolean.class, float.class, String.class},
                        new Object[]{false, 1f, "dual shade native sync"});
                invokeMethod(collapseNotificationMethod, notificationController, args);
            } else if (params.length == 2) {
                Object[] args = packPermutedArgs(collapseNotificationMethod,
                        new Class<?>[]{boolean.class, float.class},
                        new Object[]{false, 1f});
                invokeMethod(collapseNotificationMethod, notificationController, args);
            } else {
                invokeMethod(collapseNotificationMethod, notificationController, false);
            }
        }

        void collapseNotificationWithoutAnimate() {
            if (collapseNotifWithoutAnimMethod != null) {
                invokeMethod(collapseNotifWithoutAnimMethod, notificationController);
            } else {
                collapseNotification();
            }
        }

        void expandQsPanel() {
            invokeExpand(expandQsMethod, qsManager);
        }

        void collapseQsPanel(boolean animate) {
            Object[] args = packCollapseQsArgs(collapseQsMethod, animate);
            invokeMethod(collapseQsMethod, qsManager, args);
        }

        private void invokeExpand(Method method, Object target) {
            Class<?>[] params = method.getParameterTypes();
            if (params.length == 0) {
                invokeMethod(method, target);
            } else if (params.length == 1) {
                invokeMethod(method, target, true);
            } else if (params[0] == boolean.class && params[1] == boolean.class) {
                // Match ColorOS 17's normal QS expansion: animate and reset before opening.
                invokeMethod(method, target, true, false);
            } else {
                Object[] args = packPermutedArgs(method,
                        new Class<?>[]{boolean.class, Object.class},
                        new Object[]{true, null});
                invokeMethod(method, target, args);
            }
        }

        private void resetTransitionAlpha(View view) {
            if (transitionAlphaMethod != null) {
                invokeMethod(transitionAlphaMethod, view, 1f);
            } else {
                view.setAlpha(1f);
            }
        }

        boolean active() {
            if (disabled) return false;
            try {
                return pagerView.getResources().getConfiguration().orientation
                        == Configuration.ORIENTATION_LANDSCAPE
                        && !isKeyguardVisible()
                        && isSeparateModeEnabled();
            } catch (Throwable error) {
                fail(error);
                return false;
            }
        }

        void onExpansion(boolean qs, float fraction) {
            if (qs) qsFraction = fraction;
            else notifyFraction = fraction;
            if (syncing || !active()) return;
            // Native expand emits a zero-height update before its global-layout fling.
            if (!qs && fraction <= 0f && isInstantExpanding()) return;
            if (openingDualTouch) {
                if (fraction > 0f) {
                    dualVisible = true;
                    closing = false;
                    leader = 2;
                }
            } else if (fraction > 0f && !dualVisible) {
                onFling(qs, true);
            }
            if (dualVisible && !openingDualTouch && notifyFraction <= 0f && qsFraction <= 0f) {
                dualVisible = false;
                closing = false;
                leader = 0;
                log("Both native panes collapsed");
            }
            // Do not feed either spring's output into the other animator.
            refresh();
        }

        void onFling(boolean qs, boolean expand) {
            if (syncing || !active() || expansionCallbackDepth > 0) return;
            if (expand ? dualVisible && !closing : !dualVisible || closing) return;
            leader = qs ? 2 : 1;
            dualVisible = true;
            closing = !expand;
            syncing = true;
            try {
                if (qs) {
                    if (expand) expandNotification();
                    else collapseNotification();
                } else {
                    if (expand) expandQsPanel();
                    else collapseQsPanel(true);
                }
                log("Native " + (expand ? "expand" : "collapse") + "; leader=" + leader);
            } finally {
                syncing = false;
            }
        }

        void refreshSafely() {
            try {
                refresh();
            } catch (Throwable error) {
                fail(error);
            }
        }

        void refresh() {
            if (!active()) {
                if (disabled) return;
                boolean wasDualVisible = dualVisible;
                int previousLeader = leader;
                restore();
                dualVisible = false;
                closing = false;
                leader = 0;
                openingDualTouch = false;
                openingQsFlingDecided = false;
                openingNotifFlingFired = false;
                if (wasDualVisible) {
                    if (previousLeader == 2 && !isKeyguardVisible()) {
                        collapseNotificationWithoutAnimate();
                    } else {
                        collapseQsPanel(false);
                    }
                }
                return;
            }
            if (dualVisible) {
                notificationView.setVisibility(View.VISIBLE);
                resetTransitionAlpha(notificationView);
                notificationView.setTranslationX(0f);
                View qs = getQsPanelView();
                if (qs != null) {
                    resetTransitionAlpha(qs);
                    qs.setTranslationX(0f);
                }
            }
            // Center the native-width notification cards in [0, rightColumnLeft()].
            // Clamp to >= 0 only when stack is narrower than the pager (card-width column),
            // so full-width containers (whose cards are centered inside them) can shift left.
            float rightBound = rightColumnLeft();
            float translationX;
            if (stack.getWidth() > 0 && stack.getWidth() < pagerView.getWidth() * 0.9f) {
                float targetStackLeft = Math.max(0f, (rightBound - stack.getWidth()) * 0.5f);
                translationX = targetStackLeft - layoutLeft(stack);
            } else {
                float targetLeft = (rightBound - content.getWidth()) * 0.5f;
                translationX = targetLeft - layoutLeft(content);
            }
            content.setTranslationX(translationX);
            float contentDeltaX = translationX - originalTranslation;
            syncCounterTranslatedStatusViews(contentDeltaX);
            syncLeftFakeStatusFrames();
            syncLeftDuplicateIcons();
            syncRightDuplicateClocks();
            syncRightDuplicateCarriers();
        }

        private void syncCounterTranslatedStatusViews(float contentDeltaX) {
            boolean removed = false;
            for (int i = counterTranslatedStatusViews.size() - 1; i >= 0; i--) {
                if (counterTranslatedStatusViews.get(i).isDetachedAfterAttach()) {
                    counterTranslatedStatusViews.remove(i);
                    removed = true;
                }
            }
            if (removed) {
                keyguardHeaderAttached = false;
            }
            if (!keyguardHeaderAttached) {
                if (trackCounterTranslated(findView(content, "keyguard_header"))) {
                    keyguardHeaderAttached = true;
                }
            }
            for (CounterTranslatedView entry : counterTranslatedStatusViews) {
                entry.apply(contentDeltaX);
            }
        }

        private void syncLeftFakeStatusFrames() {
            boolean removed = false;
            for (int i = duplicateFakeStatusFrames.size() - 1; i >= 0; i--) {
                if (duplicateFakeStatusFrames.get(i).isDetachedAfterAttach()) {
                    duplicateFakeStatusFrames.remove(i);
                    removed = true;
                }
            }
            if (removed) simpleFakeStatusAttached = false;
            if (!simpleFakeStatusAttached) {
                View simpleFooter = findView(notificationView, "simple_qs_footer");
                if (simpleFooter != null) {
                    // Hide the notification pane's redundant seamless fake status bar frames so
                    // only QS's unshifted separateqs_fake_status_layout drives the status bar
                    // transition without fighting or shifting left.
                    hideFakeStatusDescendants(findView(simpleFooter, "simple_qs_fake_status_layout"));
                    hideFakeStatusDescendants(findView(simpleFooter, "simple_qs_fixed_fake_status_layout"));
                    if (duplicateFakeStatusFrames.isEmpty() && simpleFooter instanceof ViewGroup) {
                        ViewGroup footerGroup = (ViewGroup) simpleFooter;
                        for (int i = 0; i < footerGroup.getChildCount(); i++) {
                            View child = footerGroup.getChildAt(i);
                            if (containsFakeStatusFrame(child)) {
                                hideFakeStatusDescendants(child);
                            }
                        }
                    }
                    if (!duplicateFakeStatusFrames.isEmpty()) {
                        simpleFakeStatusAttached = true;
                        log("Left fake status frames suppressed (" + duplicateFakeStatusFrames.size() + ")");
                    }
                }
            }
            for (HiddenView entry : duplicateFakeStatusFrames) {
                entry.hide();
            }
        }

        private void hideFakeStatusDescendants(View container) {
            if (!(container instanceof ViewGroup)) return;
            ViewGroup group = (ViewGroup) container;
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = group.getChildAt(i);
                trackHiddenView(duplicateFakeStatusFrames, child);
                if (child instanceof ViewGroup) {
                    hideFakeStatusDescendants(child);
                }
            }
        }

        private void trackHiddenView(List<HiddenView> list, View view) {
            if (view == null) return;
            for (HiddenView existing : list) {
                if (existing.view == view) return;
            }
            list.add(new HiddenView(view));
        }

        private boolean trackCounterTranslated(View view) {
            if (view == null || !isDescendantOf(view, content)) return false;
            for (CounterTranslatedView existing : counterTranslatedStatusViews) {
                if (existing.view == view) return true;
            }
            counterTranslatedStatusViews.add(new CounterTranslatedView(view));
            return true;
        }

        private boolean isDescendantOf(View view, View ancestor) {
            View current = view;
            while (current != null) {
                if (current == ancestor) return true;
                if (!(current.getParent() instanceof View)) break;
                current = (View) current.getParent();
            }
            return false;
        }

        private boolean containsFakeStatusFrame(View view) {
            if (view == null) return false;
            if (view.getClass().getSimpleName().endsWith("FakeFrame")) return true;
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) {
                    if (containsFakeStatusFrame(group.getChildAt(i))) return true;
                }
            }
            return false;
        }

        private void syncLeftDuplicateIcons() {
            // The simple header is inflated after the pager's onInit; scope to it, not keyguard/QS.
            if (duplicateIcons != null && duplicateIcons.isDetachedAfterAttach()) {
                duplicateIcons = null;
            }
            if (duplicateIcons == null) {
                View icons = findView(findView(notificationView, "simple_qs_footer"),
                        "quick_qs_status_icons");
                if (icons != null) {
                    duplicateIcons = new HiddenView(icons);
                    log("Left status icons attached");
                }
            }
            if (duplicateIcons != null) duplicateIcons.hide();
        }

        private void syncRightDuplicateClocks() {
            for (int i = duplicateRightClocks.size() - 1; i >= 0; i--) {
                if (duplicateRightClocks.get(i).isDetachedAfterAttach()) {
                    duplicateRightClocks.remove(i);
                }
            }
            if (duplicateRightClocks.isEmpty()) {
                View qs = getQsPanelView();
                if (qs != null) {
                    View entrance = findView(qs, "qs_quick_entrance_container");
                    View searchRoot = entrance != null ? entrance : qs;
                    View dateContainer = findView(searchRoot, "qs_date_container");
                    if (dateContainer != null) {
                        trackHiddenRightClock(dateContainer);
                        if (dateContainer instanceof ViewGroup) {
                            ViewGroup group = (ViewGroup) dateContainer;
                            for (int i = 0; i < group.getChildCount(); i++) {
                                trackHiddenRightClock(group.getChildAt(i));
                            }
                        }
                    } else {
                        trackHiddenRightClock(findView(searchRoot, "oplus_qs_clock"));
                        trackHiddenRightClock(findView(searchRoot, "oplus_qs_date"));
                        if (duplicateRightClocks.isEmpty()) {
                            scanRightClockFallback(searchRoot);
                        }
                    }
                    if (!duplicateRightClocks.isEmpty()) {
                        log("Right duplicate clock attached (" + duplicateRightClocks.size() + ")");
                    }
                }
            }
            for (HiddenView entry : duplicateRightClocks) {
                entry.hide();
            }
        }

        private void trackHiddenRightClock(View view) {
            if (view == null) return;
            for (HiddenView existing : duplicateRightClocks) {
                if (existing.view == view) return;
            }
            duplicateRightClocks.add(new HiddenView(view));
        }

        private void scanRightClockFallback(View view) {
            if (view == null) return;
            String simpleName = view.getClass().getSimpleName();
            // Avoid touching status-bar / fake-status-bar clock views.
            if (simpleName.contains("FakeFrame") || simpleName.contains("QuickStatusBarHeader")) {
                return;
            }
            if (simpleName.contains("QSClock") || simpleName.contains("QSDate")) {
                trackHiddenRightClock(view);
                return;
            }
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) {
                    scanRightClockFallback(group.getChildAt(i));
                }
            }
        }

        private void syncRightDuplicateCarriers() {
            for (int i = duplicateRightCarriers.size() - 1; i >= 0; i--) {
                if (duplicateRightCarriers.get(i).isDetachedAfterAttach()) {
                    duplicateRightCarriers.remove(i);
                }
            }
            if (duplicateRightCarriers.isEmpty()) {
                View qs = getQsPanelView();
                if (qs != null) {
                    View statusBarRoot = findView(qs, "qs_status_bar_container_layout");
                    if (statusBarRoot == null) {
                        statusBarRoot = findView(qs, "header");
                    }
                    if (statusBarRoot != null) {
                        View carrier = findView(statusBarRoot, "qs_carrier_text");
                        if (carrier != null) {
                            trackHiddenView(duplicateRightCarriers, carrier);
                            if (carrier.getParent() instanceof ViewGroup) {
                                ViewGroup parent = (ViewGroup) carrier.getParent();
                                if (parent != statusBarRoot && parent.getChildCount() == 1) {
                                    trackHiddenView(duplicateRightCarriers, parent);
                                }
                            }
                        } else {
                            View statusIcons = findView(statusBarRoot, "quick_qs_status_icons");
                            scanRightCarrierFallback(statusBarRoot, statusIcons);
                        }
                        if (!duplicateRightCarriers.isEmpty()) {
                            log("Right duplicate carrier attached ("
                                    + duplicateRightCarriers.size() + ")");
                        }
                    }
                }
            }
            for (HiddenView entry : duplicateRightCarriers) {
                entry.hide();
            }
        }

        private void scanRightCarrierFallback(View view, View statusIcons) {
            if (view == null || view == statusIcons) return;
            String simpleName = view.getClass().getSimpleName();
            if (simpleName.contains("FakeFrame")) return;
            if (simpleName.contains("CarrierText")) {
                trackHiddenView(duplicateRightCarriers, view);
                return;
            }
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) {
                    scanRightCarrierFallback(group.getChildAt(i), statusIcons);
                }
            }
        }

        float rightColumnLeft() {
            View qs = getQsPanelView();
            int pagerWidth = pagerView.getWidth();
            if (qs == null || pagerWidth <= 0) return pagerWidth;

            View column = findView(qs, "personal_tiles_container");
            if (column != null && column.getWidth() > 0) {
                return layoutLeft(column) + column.getPaddingLeft();
            }
            for (String fallbackId : QS_COLUMN_FALLBACK_IDS) {
                View candidate = findView(qs, fallbackId);
                if (candidate != null && candidate.getWidth() > 0
                        && candidate.getWidth() < pagerWidth) {
                    return layoutLeft(candidate) + candidate.getPaddingLeft();
                }
            }
            float detected = detectRightColumnLeft(qs, pagerWidth);
            if (detected > 0f && detected < pagerWidth) {
                return detected;
            }
            if (qs.getWidth() > 0 && qs.getWidth() < pagerWidth) {
                return layoutLeft(qs) + qs.getPaddingLeft();
            }
            if (qs.getWidth() > 0) {
                if (dualVisible && !loggedMissingRightColumn) {
                    loggedMissingRightColumn = true;
                    warn("personal_tiles_container not found; falling back to screen midpoint");
                }
                return dualVisible ? pagerWidth * 0.5f : pagerWidth;
            }
            return pagerWidth;
        }

        private float detectRightColumnLeft(View root, int pagerWidth) {
            float[] minLeft = {Float.MAX_VALUE};
            scanRightColumn(root, pagerWidth, minLeft);
            return minLeft[0] == Float.MAX_VALUE ? -1f : minLeft[0];
        }

        private void scanRightColumn(View view, int pagerWidth, float[] minLeft) {
            if (view.getVisibility() != View.VISIBLE
                    || view.getWidth() <= 0 || view.getHeight() <= 0) {
                return;
            }
            float viewLeft = layoutLeft(view);
            float left = viewLeft + view.getPaddingLeft();
            float right = viewLeft + view.getWidth() - view.getPaddingRight();
            boolean narrowerThanScreen = view.getWidth() < pagerWidth * 0.85f;
            boolean inRightArea = left >= pagerWidth * 0.30f && right >= pagerWidth * 0.55f;
            if (narrowerThanScreen && inRightArea) {
                boolean meaningful = view.getWidth() >= pagerWidth * 0.15f
                        || view.isClickable()
                        || !(view instanceof ViewGroup);
                if (meaningful) {
                    if (left < minLeft[0]) minLeft[0] = left;
                    return;
                }
            }
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) {
                    scanRightColumn(group.getChildAt(i), pagerWidth, minLeft);
                }
            }
        }

        float layoutLeft(View view) {
            // Screen coordinates include the native closing scale/translation; layout coordinates do not.
            float left = 0f;
            View current = view;
            while (current != null && current != pagerView) {
                left += current.getLeft();
                if (!(current.getParent() instanceof View)) {
                    return left - layoutLeftToRoot(pagerView);
                }
                current = (View) current.getParent();
                left -= current.getScrollX();
            }
            return left;
        }

        private float layoutLeftToRoot(View view) {
            float left = 0f;
            View current = view;
            while (current != null) {
                left += current.getLeft();
                if (!(current.getParent() instanceof View)) break;
                current = (View) current.getParent();
                left -= current.getScrollX();
            }
            return left;
        }

        private boolean isNotificationRow(View view) {
            if (notificationRow != null) return notificationRow.isInstance(view);
            return view.getClass().getSimpleName().contains("NotificationRow");
        }

        boolean notificationContentAt(MotionEvent event) {
            if (getChildAtPositionMethod != null) {
                int[] location = new int[2];
                stack.getLocationOnScreen(location);
                Object[] args = packGetChildAtPositionArgs(getChildAtPositionMethod,
                        event.getRawX() - location[0], event.getRawY() - location[1]);
                Object result = invokeMethod(getChildAtPositionMethod, stack, args);
                if (result instanceof View) {
                    View child = (View) result;
                    if (isNotificationRow(child)) return true;
                    if (interactiveAt(child, event)) return true;
                }
            } else if (stack instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) stack;
                int rawX = (int) event.getRawX();
                int rawY = (int) event.getRawY();
                Rect bounds = new Rect();
                for (int i = group.getChildCount() - 1; i >= 0; i--) {
                    View child = group.getChildAt(i);
                    if (!child.isShown() || child.getAlpha() == 0f) continue;
                    if (!child.getGlobalVisibleRect(bounds) || !bounds.contains(rawX, rawY)) {
                        continue;
                    }
                    if (isNotificationRow(child) || interactiveAt(child, event)) return true;
                }
            }
            return interactiveAt(content, event);
        }

        boolean interactiveAt(View view, MotionEvent event) {
            // Row/scroll hit-testing is handled above, not by the full-height stack's touchability.
            if (view == stack || !view.isShown() || view.getAlpha() == 0f) return false;
            Rect bounds = new Rect();
            if (!view.getGlobalVisibleRect(bounds)
                    || !bounds.contains((int) event.getRawX(), (int) event.getRawY())) return false;
            if (view.isEnabled() && (view.isClickable() || view.isLongClickable())) return true;
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) {
                    if (interactiveAt(group.getChildAt(i), event)) return true;
                }
            }
            return false;
        }

        Object handleOpeningTouch(XposedInterface.Chain chain, MotionEvent event)
                throws Throwable {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                if (event.getDownTime() == lastOpeningDownTime) {
                    return chain.proceed();
                }
                if (!dualVisible && notifyFraction <= 0f && qsFraction <= 0f) {
                    Object result = chain.proceed();
                    if (Boolean.TRUE.equals(result) && active()) {
                        try {
                            lastOpeningDownTime = event.getDownTime();
                            openingQsFlingDecided = false;
                            openingNotifFlingFired = false;
                            openingDualTouch = true;
                            refresh();
                            if (!dispatchOpeningToNotification(event)) {
                                openingDualTouch = false;
                            }
                        } catch (Throwable error) {
                            openingDualTouch = false;
                            fail(error);
                        }
                    }
                    return result;
                }
                return chain.proceed();
            }
            if (!openingDualTouch) {
                return chain.proceed();
            }
            Object result = chain.proceed();
            try {
                dispatchOpeningToNotification(event);
            } catch (Throwable error) {
                fail(error);
            } finally {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    try {
                        finishOpeningDualTouch();
                    } catch (Throwable error) {
                        openingDualTouch = false;
                        fail(error);
                    }
                }
            }
            return result;
        }

        private boolean dispatchOpeningToNotification(MotionEvent event) {
            MotionEvent copy = MotionEvent.obtain(event);
            try {
                return notificationView.dispatchTouchEvent(copy);
            } finally {
                copy.recycle();
            }
        }

        private void finishOpeningDualTouch() {
            boolean qsDecided = openingQsFlingDecided;
            boolean qsExpand = openingQsFlingExpand;
            boolean notifFired = openingNotifFlingFired;
            openingDualTouch = false;
            openingQsFlingDecided = false;
            openingNotifFlingFired = false;
            if (!active()) return;
            if (qsDecided) {
                if (qsExpand) {
                    dualVisible = true;
                    closing = false;
                    leader = 2;
                    if (!notifFired && notifyFraction < 1f) {
                        syncing = true;
                        try {
                            expandNotification();
                        } finally {
                            syncing = false;
                        }
                    }
                    log("Dual interactive expand; leader=2; notifFling=" + notifFired);
                } else {
                    if (!notifFired && notifyFraction > 0f) {
                        closing = true;
                        syncing = true;
                        try {
                            collapseNotification();
                        } finally {
                            syncing = false;
                        }
                    }
                    log("Dual interactive cancel; leader=2; notifFling=" + notifFired);
                }
            } else if (notifyFraction > 0f && qsFraction <= 0f) {
                closing = true;
                syncing = true;
                try {
                    collapseNotification();
                } finally {
                    syncing = false;
                }
            } else if (qsFraction > 0f && notifyFraction <= 0f) {
                onFling(true, true);
            }
            if (dualVisible && notifyFraction <= 0f && qsFraction <= 0f) {
                dualVisible = false;
                closing = false;
                leader = 0;
            }
            refresh();
        }

        boolean dispatch(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                // QS already implements native blank-space tap and upward-swipe collapse.
                touchOnQs = event.getRawX() >= rightColumnLeft() || !notificationContentAt(event);
                leader = touchOnQs ? 2 : 1;
            }
            if (touchOnQs) {
                dispatchingQs = true;
                try {
                    if (qsDispatchTouchMethod != null) {
                        return Boolean.TRUE.equals(invokeMethod(qsDispatchTouchMethod, qsManager, event));
                    }
                    View qs = getQsPanelView();
                    return qs != null && dispatchTranslated(qs, event);
                } finally {
                    dispatchingQs = false;
                }
            }
            // Bypass the panel's old, centered QS hit region, preserving native row gestures.
            return dispatchTranslated(content, event);
        }

        private boolean dispatchTranslated(View target, MotionEvent event) {
            int[] location = new int[2];
            target.getLocationOnScreen(location);
            MotionEvent translated = MotionEvent.obtain(event);
            translated.setLocation(event.getRawX() - location[0], event.getRawY() - location[1]);
            try {
                return target.dispatchTouchEvent(translated);
            } finally {
                translated.recycle();
            }
        }

        void restore() {
            content.setTranslationX(originalTranslation);
            for (CounterTranslatedView entry : counterTranslatedStatusViews) {
                entry.restore();
            }
            for (HiddenView entry : duplicateFakeStatusFrames) {
                entry.restore();
            }
            if (duplicateIcons != null) duplicateIcons.restore();
            for (HiddenView entry : duplicateRightClocks) {
                entry.restore();
            }
            for (HiddenView entry : duplicateRightCarriers) {
                entry.restore();
            }
        }

        void dispose() {
            disabled = true;
            content.removeOnLayoutChangeListener(layoutListener);
            restore();
        }
    }
}
