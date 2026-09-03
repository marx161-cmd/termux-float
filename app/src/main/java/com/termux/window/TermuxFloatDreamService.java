package com.termux.window;

import android.service.dreams.DreamService;
import android.view.LayoutInflater;

import com.termux.shared.logger.Logger;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.shared.termux.terminal.TermuxTerminalSessionClientBase;
import com.termux.shared.termux.terminal.TermuxTerminalViewClientBase;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public class TermuxFloatDreamService extends DreamService {

    private static final String LOG_TAG = "TermuxFloatDreamService";

    private static final int DEFAULT_FONT_SIZE = 14;
    private static final int DEFAULT_TRANSCRIPT_ROWS = 2000;

    private static final String SCREENSAVER_CMD_FILE_PATH = TermuxConstants.TERMUX_HOME_DIR_PATH + "/.termux/screensaver.cmd";
    private static final String DEFAULT_SCREENSAVER_COMMAND = "sudo btop";

    private TerminalView mTerminalView;
    private TermuxSession mSession;
    private DreamTerminalSessionClient mSessionClient;

    @Override
    public void onAttachedToWindow() {
        super.onAttachedToWindow();

        setInteractive(false);
        setFullscreen(true);

        LayoutInflater inflater = LayoutInflater.from(this);
        mTerminalView = (TerminalView) inflater.inflate(R.layout.dream_terminal, null);
        mTerminalView.setTextSize(DEFAULT_FONT_SIZE);
        mTerminalView.setTerminalViewClient(new TermuxTerminalViewClientBase());

        setContentView(mTerminalView);

        mSessionClient = new DreamTerminalSessionClient();
        mSession = createTermuxSession();
        if (mSession != null) {
            mTerminalView.attachSession(mSession.getTerminalSession());
        } else {
            Logger.logError(LOG_TAG, "Failed to create dream TermuxSession");
            finish();
        }
    }

    @Override
    public void onDetachedFromWindow() {
        super.onDetachedFromWindow();

        if (mSession != null) {
            mSession.killIfExecuting(this, false);
            mSession = null;
        }
        mTerminalView = null;
        mSessionClient = null;
    }

    private TermuxSession createTermuxSession() {
        ExecutionCommand executionCommand = new ExecutionCommand(0, null, null, null,
                TermuxConstants.TERMUX_HOME_DIR_PATH,
                ExecutionCommand.Runner.TERMINAL_SESSION.getName(), false);
        executionCommand.terminalTranscriptRows = DEFAULT_TRANSCRIPT_ROWS;

        TermuxSession newTermuxSession = TermuxSession.execute(this, executionCommand,
                mSessionClient, null, new TermuxShellEnvironment(), null, false);
        if (newTermuxSession == null) {
            Logger.logError(LOG_TAG, "Failed to execute new dream TermuxSession command");
        }
        return newTermuxSession;
    }

    private String getScreensaverCommand() {
        File cmdFile = new File(SCREENSAVER_CMD_FILE_PATH);
        try {
            if (cmdFile.isFile() && cmdFile.canRead()) {
                FileInputStream in = new FileInputStream(cmdFile);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
                in.close();

                String content = new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
                if (!content.isEmpty()) {
                    return content;
                }
            }
        } catch (IOException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to read screensaver command file", e);
        }
        return DEFAULT_SCREENSAVER_COMMAND;
    }

    private class DreamTerminalSessionClient extends TermuxTerminalSessionClientBase {

        private boolean mCommandSent = false;

        @Override
        public void onTextChanged(TerminalSession changedSession) {
            if (mTerminalView != null) {
                mTerminalView.onScreenUpdated();
            }
        }

        @Override
        public void setTerminalShellPid(TerminalSession session, int pid) {
            if (mCommandSent) {
                return;
            }
            mCommandSent = true;

            String command = getScreensaverCommand();
            Logger.logDebug(LOG_TAG, "Injecting screensaver command into shell: " + command);
            session.write(command + "\n");
        }

        @Override
        public void onSessionFinished(TerminalSession finishedSession) {
            Logger.logDebug(LOG_TAG, "Dream shell session finished");
        }
    }
}
