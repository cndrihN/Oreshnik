#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define PATH_CAP 4096

int main(int argc, char **argv) {
    const char *java_home = getenv("JAVA_HOME");
    const char *android_home = getenv("ANDROID_HOME");
    if (java_home == NULL || java_home[0] == '\0') {
        fprintf(stderr, "Oreshnik javac: JAVA_HOME is not configured.\n");
        return 2;
    }
    if (android_home == NULL || android_home[0] == '\0') {
        fprintf(stderr, "Oreshnik javac: ANDROID_HOME is not configured.\n");
        return 2;
    }

    char java_path[PATH_CAP];
    char ecj_path[PATH_CAP];
    int a = snprintf(java_path, sizeof(java_path), "%s/bin/java", java_home);
    int b = snprintf(ecj_path, sizeof(ecj_path), "%s/build-tools/36.0.0/lib/ecj.jar", android_home);
    if (a <= 0 || (size_t)a >= sizeof(java_path) || b <= 0 || (size_t)b >= sizeof(ecj_path)) {
        fprintf(stderr, "Oreshnik javac: runtime path is too long.\n");
        return 2;
    }
    if (access(java_path, X_OK) != 0) {
        fprintf(stderr, "Oreshnik javac: Java launcher is unavailable at %s: %s\n", java_path, strerror(errno));
        return 2;
    }
    if (access(ecj_path, R_OK) != 0) {
        fprintf(stderr, "Oreshnik javac: Eclipse compiler is unavailable at %s: %s\n", ecj_path, strerror(errno));
        return 2;
    }

    /* java + headless flag + bounded heap + classpath + ECJ main + original javac args */
    char **child_argv = calloc((size_t)argc + 6U, sizeof(char *));
    if (child_argv == NULL) {
        fprintf(stderr, "Oreshnik javac: out of memory.\n");
        return 2;
    }
    child_argv[0] = java_path;
    child_argv[1] = "-Djava.awt.headless=true";
    child_argv[2] = "-Xmx1536m";
    child_argv[3] = "-cp";
    child_argv[4] = ecj_path;
    child_argv[5] = "org.eclipse.jdt.internal.compiler.batch.Main";
    for (int i = 1; i < argc; ++i) {
        child_argv[i + 5] = argv[i];
    }
    child_argv[argc + 5] = NULL;

    execv(java_path, child_argv);
    fprintf(stderr, "Oreshnik javac: could not start Android Java runtime: %s\n", strerror(errno));
    free(child_argv);
    return 127;
}
