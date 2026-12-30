package com.google.mediapipe.tasks.core.logging;

import android.content.Context;

/**
 * Substitui o registrador original do MediaPipe, que mandava estatísticas de uso para o Google
 * (e exigia as bibliotecas datatransport). Aqui não registra nem envia nada.
 */
public class TasksStatsProtoLogger implements TasksStatsLogger {
    public static TasksStatsProtoLogger create(Context context, String taskNameStr, String taskRunningModeStr) {
        return new TasksStatsProtoLogger();
    }

    @Override public void logSessionStart() {}
    @Override public void logSessionClone() {}
    @Override public void recordCpuInputArrival(long packetTimestamp) {}
    @Override public void recordGpuInputArrival(long packetTimestamp) {}
    @Override public void recordInvocationEnd(long packetTimestamp) {}
    @Override public void logInvocationReport(StatsSnapshot stats) {}
    @Override public void logSessionEnd() {}
    @Override public void logInitError() {}
}
