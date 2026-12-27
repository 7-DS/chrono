#include <jni.h>
#include <pty.h>
#include <unistd.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <errno.h>
#include <android/log.h>

#define TAG "ChronoPtyBridge"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

JNIEXPORT jintArray JNICALL
Java_com_chrono_ssh_core_service_PtyBridge_nativeForkPty(
    JNIEnv *env, jclass cls,
    jstring jCmd, jobjectArray jArgs, jobjectArray jEnvVars,
    jint rows, jint cols)
{
    jintArray result = (*env)->NewIntArray(env, 2);
    if (!result) return NULL;
    jint buf[2] = {-1, ENOMEM};

    if (!jCmd || !jArgs || !jEnvVars) {
        buf[1] = EINVAL;
        (*env)->SetIntArrayRegion(env, result, 0, 2, buf);
        return result;
    }

    const char *cmd = (*env)->GetStringUTFChars(env, jCmd, NULL);
    if (!cmd) {
        (*env)->SetIntArrayRegion(env, result, 0, 2, buf);
        return result;
    }

    int argc = (*env)->GetArrayLength(env, jArgs);
    char **argv = calloc((size_t)argc + 1, sizeof(char *));
    jobject *argRefs = argc > 0 ? calloc((size_t)argc, sizeof(jobject)) : NULL;
    if (!argv || (argc > 0 && !argRefs)) {
        free(argv);
        free(argRefs);
        (*env)->ReleaseStringUTFChars(env, jCmd, cmd);
        (*env)->SetIntArrayRegion(env, result, 0, 2, buf);
        return result;
    }

    int envc = (*env)->GetArrayLength(env, jEnvVars);
    char **envp = calloc((size_t)envc + 1, sizeof(char *));
    jobject *envRefs = envc > 0 ? calloc((size_t)envc, sizeof(jobject)) : NULL;
    if (!envp || (envc > 0 && !envRefs)) {
        free(argv);
        free(argRefs);
        free(envp);
        free(envRefs);
        (*env)->ReleaseStringUTFChars(env, jCmd, cmd);
        (*env)->SetIntArrayRegion(env, result, 0, 2, buf);
        return result;
    }

    int ok = 1;
    for (int i = 0; i < argc; i++) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, jArgs, i);
        if (!s) { ok = 0; break; }
        argRefs[i] = s;
        argv[i] = (char *)(*env)->GetStringUTFChars(env, s, NULL);
        if (!argv[i]) { ok = 0; break; }
    }
    argv[argc] = NULL;

    for (int i = 0; ok && i < envc; i++) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, jEnvVars, i);
        if (!s) { ok = 0; break; }
        envRefs[i] = s;
        envp[i] = (char *)(*env)->GetStringUTFChars(env, s, NULL);
        if (!envp[i]) { ok = 0; break; }
    }
    envp[envc] = NULL;

    if (!ok) {
        buf[0] = -1;
        buf[1] = EINVAL;
    } else {
        struct winsize ws;
        memset(&ws, 0, sizeof(ws));
        ws.ws_row = rows;
        ws.ws_col = cols;

        int masterFd;
        pid_t pid = forkpty(&masterFd, NULL, NULL, &ws);

        if (pid < 0) {
            LOGE("forkpty failed: %s", strerror(errno));
            buf[0] = -1;
            buf[1] = errno;
        } else if (pid == 0) {
            // Avoid async-signal-unsafe logging (LOGE) after forkpty in multi-threaded process.
            execve(cmd, argv, envp);
            _exit(127);
        } else {
            buf[0] = masterFd;
            buf[1] = pid;
        }
    }

    (*env)->ReleaseStringUTFChars(env, jCmd, cmd);
    for (int i = 0; i < argc; i++) {
        if (argRefs[i]) {
            if (argv[i]) (*env)->ReleaseStringUTFChars(env, (jstring)argRefs[i], argv[i]);
            (*env)->DeleteLocalRef(env, argRefs[i]);
        }
    }
    for (int i = 0; i < envc; i++) {
        if (envRefs[i]) {
            if (envp[i]) (*env)->ReleaseStringUTFChars(env, (jstring)envRefs[i], envp[i]);
            (*env)->DeleteLocalRef(env, envRefs[i]);
        }
    }
    free(argv);
    free(argRefs);
    free(envp);
    free(envRefs);

    (*env)->SetIntArrayRegion(env, result, 0, 2, buf);
    return result;
}

JNIEXPORT jint JNICALL
Java_com_chrono_ssh_core_service_PtyBridge_nativeSetSize(
    JNIEnv *env, jclass cls,
    jint fd, jint rows, jint cols)
{
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = rows;
    ws.ws_col = cols;
    return ioctl(fd, TIOCSWINSZ, &ws);
}

JNIEXPORT jint JNICALL
Java_com_chrono_ssh_core_service_PtyBridge_nativeWaitPid(
    JNIEnv *env, jclass cls, jint pid)
{
    int status;
    if (waitpid(pid, &status, 0) < 0) return -1;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return -1;
}
