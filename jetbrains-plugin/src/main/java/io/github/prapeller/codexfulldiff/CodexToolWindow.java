package io.github.prapeller.codexfulldiff;

import com.intellij.ml.llm.core.chat.context.ChatRetrievalSession;
import com.intellij.ml.llm.core.chat.proxy.AIAssistantProxyBackdoorsKt;
import com.intellij.ml.llm.core.chat.session.ChatCreationContext;
import com.intellij.ml.llm.core.chat.session.ChatOrigin;
import com.intellij.ml.llm.core.chat.session.ChatSession;
import com.intellij.ml.llm.core.chat.session.ChatSessionHost;
import com.intellij.ml.llm.core.chat.session.ChatSessionVm;
import com.intellij.ml.llm.core.chat.session.ChatSourceAction;
import com.intellij.ml.llm.core.chat.ui.chat.AIAssistantChatPanel;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.CoroutinesKt;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.startup.ProjectActivity;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.SimpleListCellRenderer;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.content.ContentFactory;
import com.intellij.util.ui.JBUI;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
import kotlinx.coroutines.BuildersKt;
import kotlinx.coroutines.Dispatchers;

import javax.swing.JButton;
import javax.swing.JPanel;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.util.Comparator;
import java.util.List;

public final class CodexToolWindow implements ToolWindowFactory {
    private static final Logger LOG = Logger.getInstance(CodexToolWindow.class);

    public static final class RegisterAgent implements ProjectActivity {
        @Override
        public Object execute(Project project, Continuation<? super Unit> continuation) {
            ManagedAgentRuntime.getInstance().register();
            return Unit.INSTANCE;
        }
    }

    @Override
    public void createToolWindowContent(Project project, ToolWindow window) {
        var view = new View(project);
        var content = ContentFactory.getInstance().createContent(view.root, "", false);
        content.setDisposer(view);
        window.getContentManager().addContent(content);
        view.prepare(false);
    }

    private static final class View implements Disposable {
        private final Project project;
        private final ManagedAgentRuntime runtime = ManagedAgentRuntime.getInstance();
        private final JPanel root = new JPanel(new BorderLayout());
        private final JButton newChat = new JButton("New Chat");
        private final JButton history = new JButton("History");
        private final JButton update = new JButton("Update ACP");
        private final JBLabel status = new JBLabel();
        private final JPanel body = new JPanel(new BorderLayout());
        private final JButton retry = new JButton("Retry setup");
        private AIAssistantChatPanel chatPanel;
        private String installedVersion;
        private boolean disposed;

        private View(Project project) {
            this.project = project;
            var actions = new JPanel(new FlowLayout(FlowLayout.LEADING, JBUI.scale(4), JBUI.scale(3)));
            actions.add(newChat);
            actions.add(history);
            actions.add(update);
            actions.add(retry);
            retry.setVisible(false);
            status.setBorder(JBUI.Borders.empty(4, 8));
            root.add(actions, BorderLayout.NORTH);
            root.add(body, BorderLayout.CENTER);
            root.add(status, BorderLayout.SOUTH);
            newChat.addActionListener(event -> openNewChat());
            history.addActionListener(event -> showHistory());
            update.addActionListener(event -> prepare(true));
            retry.addActionListener(event -> prepare(false));
        }

        private void setBusy(boolean busy) {
            newChat.setEnabled(!busy && installedVersion != null);
            history.setEnabled(!busy && installedVersion != null);
            update.setEnabled(!busy && installedVersion != null);
            retry.setVisible(!busy && installedVersion == null);
        }

        private void prepare(boolean upgrade) {
            setBusy(true);
            status.setText(upgrade ? "Checking for an ACP update…" : "Preparing Codex Full Diff…");
            new Task.Backgroundable(project, upgrade ? "Update Codex ACP" : "Set Up Codex Full Diff", true) {
                private ManagedAgentRuntime.Launch launch;

                @Override
                public void run(ProgressIndicator indicator) {
                    runtime.register();
                    try {
                        launch = runtime.prepare(upgrade, indicator);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new com.intellij.openapi.progress.ProcessCanceledException(e);
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }

                @Override
                public void onSuccess() {
                    if (disposed || project.isDisposed()) {
                        return;
                    }
                    var changed = installedVersion != null && !installedVersion.equals(launch.version());
                    installedVersion = launch.version();
                    status.setText(upgrade && changed ? "ACP " + installedVersion + " ready for new connections" : versionLabel());
                    setBusy(false);
                    if (chatPanel == null) {
                        var chats = savedChats();
                        if (chats.isEmpty()) {
                            openNewChat();
                        } else {
                            showChat(chats.getFirst());
                        }
                    }
                }

                @Override
                public void onCancel() {
                    finishWithStatus(upgrade ? versionLabel() : "Codex ACP setup canceled.");
                }

                @Override
                public void onThrowable(Throwable error) {
                    LOG.warn("Could not prepare Codex ACP", error);
                    var detail = error instanceof java.io.UncheckedIOException ? error.getCause().getMessage() : error.getMessage();
                    var prefix = upgrade ? versionLabel() + " · Update failed" : "Codex ACP setup failed";
                    finishWithStatus(detail == null ? prefix : prefix + " · " + detail);
                }
            }.queue();
        }

        private String versionLabel() {
            return "ACP " + installedVersion;
        }

        private void finishWithStatus(String message) {
            if (!disposed && !project.isDisposed()) {
                status.setText(message);
                status.setToolTipText(message);
                setBusy(false);
            }
        }

        private void openNewChat() {
            setBusy(true);
            new Task.Backgroundable(project, "Open Codex Chat", false) {
                private ChatSessionVm chat;

                @Override
                public void run(ProgressIndicator indicator) {
                    var context = new ChatCreationContext(ChatOrigin.AIAssistantTool.INSTANCE, ChatSourceAction.NEW_CHAT,
                            null, List.of(), null);
                    try {
                        ChatSession session = BuildersKt.runBlocking(CoroutinesKt.getEDT(Dispatchers.INSTANCE), (scope, continuation) ->
                                ChatSessionHost.Companion.getInstance(project).createChatSession(context,
                                        ChatRetrievalSession.Companion.create(project), continuation));
                        chat = (ChatSessionVm) session;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new com.intellij.openapi.progress.ProcessCanceledException(e);
                    }
                }

                @Override
                public void onSuccess() {
                    if (disposed || project.isDisposed()) {
                        return;
                    }
                    var modes = chat.getChatMode();
                    var mode = modes.getModeById(ManagedAgentRuntime.MODE_ID);
                    if (mode == null) {
                        ChatSessionHost.Companion.getInstance(project).removeChatSession(chat.getSession());
                        finishWithStatus("JetBrains AI Assistant could not load the Codex Full Diff agent.");
                        return;
                    }
                    modes.setChatMode(mode, false);
                    showChat(chat);
                    setBusy(false);
                }

                @Override
                public void onThrowable(Throwable error) {
                    LOG.warn("Could not open a Codex chat", error);
                    finishWithStatus("Could not open a Codex chat.");
                }
            }.queue();
        }

        private List<ChatSessionVm> savedChats() {
            return ChatSessionHost.Companion.getInstance(project).getAllChats().stream()
                    .filter(session -> session instanceof ChatSessionVm && !session.getMessages().isEmpty())
                    .map(session -> (ChatSessionVm) session)
                    .filter(chat -> ManagedAgentRuntime.MODE_ID.equals(chat.getCurrentChatMode().getId()))
                    .sorted(Comparator.comparingLong((ChatSessionVm chat) -> chat.getSession().getTimestamp()).reversed())
                    .toList();
        }

        private void showHistory() {
            var chats = savedChats();
            if (chats.isEmpty()) {
                status.setText("No Codex Full Diff chats yet.");
                return;
            }
            JBPopupFactory.getInstance().createPopupChooserBuilder(chats)
                    .setTitle("Codex Full Diff History")
                    .setRenderer(SimpleListCellRenderer.create("Codex Chat", chat -> chat.getSession().getTitle().getText()))
                    .setItemChosenCallback(this::showChat)
                    .createPopup()
                    .showUnderneathOf(history);
        }

        private void showChat(ChatSessionVm chat) {
            var panel = new AIAssistantChatPanel(project, AIAssistantProxyBackdoorsKt.asChatPanelProxy(chat), null);
            Disposer.register(this, panel);
            panel.initialize();
            if (chatPanel != null) {
                body.remove(chatPanel);
                Disposer.dispose(chatPanel);
            }
            chatPanel = panel;
            body.add(panel, BorderLayout.CENTER);
            body.revalidate();
            body.repaint();
            panel.beforeShown();
        }

        @Override
        public void dispose() {
            disposed = true;
        }
    }
}
