package io.github.prapeller.codexfulldiff;

import com.intellij.icons.AllIcons;
import com.intellij.ml.llm.core.chat.session.ChatSessionVm;
import com.intellij.ml.llm.core.chat.ui.chat.input.chatModeSelector.NewChatMode;
import com.intellij.ml.llm.core.chat.ui.chat.input.toggle.AiChatToolbarControl;
import com.intellij.ml.llm.core.chat.ui.chat.input.toggle.AiChatToolbarToggleProvider;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.ui.popup.JBPopup;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.ui.awt.RelativePoint;
import com.intellij.ui.components.JBLabel;
import com.intellij.util.concurrency.AppExecutorUtil;
import com.intellij.util.ui.JBUI;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
import kotlinx.coroutines.CoroutineScope;
import kotlinx.coroutines.flow.FlowKt;
import kotlinx.coroutines.flow.SharingStarted;
import kotlinx.coroutines.flow.StateFlow;
import kotlinx.coroutines.flow.StateFlowKt;

import javax.swing.BoxLayout;
import javax.swing.Icon;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import java.awt.MouseInfo;
import java.awt.Point;
import java.io.IOException;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.List;

public final class LimitsToolbarProvider implements AiChatToolbarToggleProvider {
    @Override
    public AiChatToolbarControl getControl(ChatSessionVm chat, CoroutineScope scope) {
        return new LimitsControl(chat, scope);
    }

    private static boolean isCodexFullDiff(NewChatMode mode) {
        return mode instanceof NewChatMode.Agent agent &&
                ("acp.codex-full-diff".equals(agent.getAgentModel().getId()) ||
                        ManagedAgentRuntime.MODE_ID.equals(agent.getAgentModel().getId()));
    }

    private static final class LimitsControl extends AiChatToolbarControl.Toggle {
        private static final Logger LOG = Logger.getInstance(LimitsControl.class);
        private static final DateTimeFormatter RESET_TIME =
                DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
                        .withZone(ZoneId.systemDefault());

        private final ChatSessionVm chat;
        private final StateFlow<Boolean> visible;
        private final StateFlow<Boolean> inactive = StateFlowKt.MutableStateFlow(false);
        private JBPopup popup;

        private LimitsControl(ChatSessionVm chat, CoroutineScope scope) {
            super(scope);
            this.chat = chat;
            var mode = chat.getChatMode().getCurrentChatMode();
            visible = FlowKt.stateIn(
                    FlowKt.map(mode, (value, continuation) -> isCodexFullDiff(value)),
                    scope, SharingStarted.Companion.getEagerly(), isCodexFullDiff(mode.getValue()));
        }

        @Override
        public StateFlow<Boolean> isVisible() {
            return visible;
        }

        @Override
        public String getToggleText() {
            return "Limits";
        }

        @Override
        public Icon getIcon() {
            return AllIcons.General.Information;
        }

        @Override
        public String getTooltip() {
            return "Show Codex account limits";
        }

        @Override
        public StateFlow<Boolean> getActivatedFlow() {
            return inactive;
        }

        @Override
        public StateFlow<Boolean> isDisabled() {
            return inactive;
        }

        @Override
        public Object onClick(boolean currentState, Continuation<? super Unit> continuation) {
            var pointer = MouseInfo.getPointerInfo();
            Point anchor = pointer == null ? null : pointer.getLocation();
            ApplicationManager.getApplication().invokeLater(() -> showLimits(anchor));
            return Unit.INSTANCE;
        }

        private void showLimits(Point anchor) {
            if (chat.getProject().isDisposed() || !visible.getValue()) {
                return;
            }
            if (popup != null && popup.isVisible()) {
                popup.cancel();
                return;
            }
            var content = new JPanel();
            content.setLayout(new BoxLayout(content, BoxLayout.Y_AXIS));
            content.setBorder(JBUI.Borders.empty(12));
            content.add(new JBLabel("Loading Codex account limits…"));
            var opened = JBPopupFactory.getInstance().createComponentPopupBuilder(content, null)
                    .setTitle("Codex limits")
                    .setCancelOnClickOutside(true)
                    .createPopup();
            popup = opened;
            if (anchor == null) {
                opened.showCenteredInCurrentWindow(chat.getProject());
            } else {
                opened.show(RelativePoint.fromScreen(anchor));
            }

            var basePath = chat.getProject().getBasePath();
            var projectDir = basePath == null ? null : Path.of(basePath);
            var managed = ManagedAgentRuntime.MODE_ID.equals(chat.getCurrentChatMode().getId());
            AppExecutorUtil.getAppExecutorService().execute(() -> loadLimits(opened, content, projectDir, managed));
        }

        private void loadLimits(JBPopup opened, JPanel content, Path projectDir, boolean managed) {
            try {
                var windows = managed ? AccountLimits.readManaged(projectDir) : AccountLimits.read(projectDir);
                update(opened, content, () -> renderWindows(content, windows));
            } catch (IOException | RuntimeException e) {
                LOG.warn("Could not read Codex account limits", e);
                update(opened, content, () -> content.add(new JBLabel("Codex account limits are unavailable.")));
            }
        }

        private void update(JBPopup opened, JPanel content, Runnable render) {
            ApplicationManager.getApplication().invokeLater(() -> {
                if (opened.isDisposed() || chat.getProject().isDisposed()) {
                    return;
                }
                content.removeAll();
                render.run();
                content.revalidate();
                opened.pack(true, true);
            });
        }

        private static void renderWindows(JPanel content, List<AccountLimits.Window> windows) {
            if (windows.isEmpty()) {
                content.add(new JBLabel("This account returned no usage windows."));
                return;
            }
            for (var window : windows) {
                var label = new JBLabel(windowName(window.minutes()) + "  ·  " + window.remainingPercent() + "% left");
                label.setBorder(JBUI.Borders.emptyTop(6));
                content.add(label);
                var remaining = new JProgressBar(0, 100);
                remaining.setValue(window.remainingPercent());
                content.add(remaining);
                if (window.resetsAt() != null) {
                    content.add(new JBLabel("Resets " + RESET_TIME.format(window.resetsAt())));
                }
            }
        }

        private static String windowName(int minutes) {
            if (minutes == 10080) {
                return "Weekly";
            }
            return minutes % 60 == 0 ? minutes / 60 + " hours" : minutes + " minutes";
        }
    }
}
