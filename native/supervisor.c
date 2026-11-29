#include <errno.h>
#include <limits.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <unistd.h>

static int sibling_server(const char *launcher, const char *server) {
    const char *own_base = strrchr(launcher, '/');
    const char *server_base = strrchr(server, '/');
    if (launcher[0] != '/' || server[0] != '/' || !own_base || !server_base)
        return 0;

    const size_t directory_length = (size_t)(own_base - launcher) + 1;
    if ((size_t)(server_base - server) + 1 != directory_length ||
        strncmp(launcher, server, directory_length) != 0)
        return 0;

    ++server_base;
    return strcmp(server_base, "libconfsv_exec.so") == 0 ||
           strcmp(server_base, "libgamesv_exec.so") == 0 ||
           strcmp(server_base, "libpreflight_exec.so") == 0;
}

int main(int argc, char **argv) {
    if (argc < 3 || argc > 32)
        return 64;
    for (int i = 0; i < argc; ++i) {
        if (strnlen(argv[i], PATH_MAX) >= PATH_MAX)
            return 64;
    }

    if (argv[1][0] < '1' || argv[1][0] > '9' ||
        argv[1][strspn(argv[1], "0123456789")] != '\0' ||
        !sibling_server(argv[0], argv[2]))
        return 64;
    errno = 0;
    const long parent = strtol(argv[1], NULL, 10);
    if (errno || parent < 2 || parent > INT_MAX)
        return 64;

    if (prctl(PR_SET_PDEATHSIG, (unsigned long)SIGKILL, 0UL, 0UL, 0UL) != 0) {
        perror("prctl(PR_SET_PDEATHSIG)");
        return 70;
    }
    if (getppid() != (pid_t)parent)
        return 70;

    if (printf("LR_ANDROID_CHILD_PID %ld\n", (long)getpid()) < 0 || fflush(stdout) != 0)
        return 70;
    execv(argv[2], argv + 2);
    perror("execv");
    return 71;
}
