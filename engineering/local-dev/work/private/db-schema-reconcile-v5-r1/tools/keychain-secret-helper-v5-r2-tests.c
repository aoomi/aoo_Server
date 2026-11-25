#include <CoreFoundation/CoreFoundation.h>
#include <Security/Security.h>
#include <fcntl.h>
#include <signal.h>
#include <spawn.h>
#include <stdbool.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"

extern char **environ;
static const char helper[] = "/tmp/aoo-db-keychain-helper-v5-r3/bin/keychain-secret-helper-v5-r3-test";
static const char harness[] = "/tmp/aoo-db-keychain-helper-v5-r3/test/keychain-secret-helper-v5-r3-tests";
static const char test_service[] = "com.aoo.db-reconcile-v5-r1.backup.c-test";
static const char test_account[] = "db-backup-clone-v5-r1-c-test";
static unsigned char first_secret[64], second_secret[64];

struct result { int code; size_t length; size_t output; };

__attribute__((noinline)) static void secure_wipe(void *buffer, size_t length) {
    volatile unsigned char *cursor = (volatile unsigned char *)buffer;
    while (length-- > 0) *cursor++ = 0;
}

static bool move_fd3_conflict(int *fd) {
    if (*fd != 3) return true;
    int replacement = fcntl(*fd, F_DUPFD_CLOEXEC, 10);
    if (replacement < 0) return false;
    close(*fd);
    *fd = replacement;
    return true;
}

static struct result run_path(const char *path, const char *action, bool fd3,
                              bool closed_fd3, unsigned char *secret,
                              size_t capacity) {
    struct result result = { .code = 127, .length = 0, .output = 0 };
    int secret_pipe[2] = {-1, -1}, output_pipe[2] = {-1, -1};
    if (fd3 && (pipe(secret_pipe) != 0 || !move_fd3_conflict(&secret_pipe[0]))) return result;
    if (pipe(output_pipe) != 0 || !move_fd3_conflict(&output_pipe[0])) return result;
    posix_spawn_file_actions_t actions;
    if (posix_spawn_file_actions_init(&actions) != 0) return result;
    (void)posix_spawn_file_actions_addclose(&actions, output_pipe[0]);
    if (fd3) (void)posix_spawn_file_actions_addclose(&actions, secret_pipe[0]);
    (void)posix_spawn_file_actions_adddup2(&actions, output_pipe[1], STDOUT_FILENO);
    (void)posix_spawn_file_actions_adddup2(&actions, output_pipe[1], STDERR_FILENO);
    if (fd3) (void)posix_spawn_file_actions_adddup2(&actions, secret_pipe[1], 3);
    else if (closed_fd3) (void)posix_spawn_file_actions_addclose(&actions, 3);
    (void)posix_spawn_file_actions_addclose(&actions, output_pipe[1]);
    if (fd3 && secret_pipe[1] != 3)
        (void)posix_spawn_file_actions_addclose(&actions, secret_pipe[1]);
    char *const argv[] = { (char *)path, (char *)action, NULL };
    pid_t pid = 0;
    int spawned = posix_spawn(&pid, path, &actions, NULL, argv, environ);
    posix_spawn_file_actions_destroy(&actions);
    close(output_pipe[1]);
    if (fd3) close(secret_pipe[1]);
    if (spawned != 0) return result;
    if (fd3) {
        ssize_t count;
        while (result.length < capacity &&
               (count = read(secret_pipe[0], secret + result.length,
                             capacity - result.length)) > 0)
            result.length += (size_t)count;
        unsigned char extra = 0;
        if (read(secret_pipe[0], &extra, 1) > 0) result.length++;
        secure_wipe(&extra, sizeof(extra));
        close(secret_pipe[0]);
    }
    unsigned char discard[64];
    ssize_t count;
    while ((count = read(output_pipe[0], discard, sizeof(discard))) > 0)
        result.output += (size_t)count;
    secure_wipe(discard, sizeof(discard));
    close(output_pipe[0]);
    int status = 0;
    if (waitpid(pid, &status, 0) == pid && WIFEXITED(status))
        result.code = WEXITSTATUS(status);
    return result;
}

static struct result run(const char *action, bool fd3, bool closed_fd3,
                         unsigned char *secret, size_t capacity) {
    return run_path(helper, action, fd3, closed_fd3, secret, capacity);
}

static void cleanup(void) {
    secure_wipe(first_secret, sizeof(first_secret));
    secure_wipe(second_secret, sizeof(second_secret));
    (void)run("delete", false, true, NULL, 0);
}

static void cleanup_signal(int signal_number) { cleanup(); _exit(128 + signal_number); }
static void require(bool condition, int code) { if (!condition) { cleanup(); _exit(code); } }

static CFStringRef cf_string(const char *value) {
    return CFStringCreateWithCString(kCFAllocatorDefault, value, kCFStringEncodingUTF8);
}

static int unauthorized_read(void) {
    CFMutableDictionaryRef query = CFDictionaryCreateMutable(
        kCFAllocatorDefault, 0, &kCFTypeDictionaryKeyCallBacks,
        &kCFTypeDictionaryValueCallBacks);
    CFStringRef service = cf_string(test_service), account = cf_string(test_account);
    if (query == NULL || service == NULL || account == NULL) return 91;
    CFDictionarySetValue(query, kSecClass, kSecClassGenericPassword);
    CFDictionarySetValue(query, kSecAttrService, service);
    CFDictionarySetValue(query, kSecAttrAccount, account);
    CFDictionarySetValue(query, kSecReturnRef, kCFBooleanTrue);
    CFDictionarySetValue(query, kSecMatchLimit, kSecMatchLimitOne);
    CFDictionarySetValue(query, kSecUseAuthenticationUI, kSecUseAuthenticationUIFail);
    CFTypeRef item = NULL;
    OSStatus status = SecItemCopyMatching(query, &item);
    CFRelease(query); CFRelease(service); CFRelease(account);
    if (status != errSecSuccess || item == NULL) return 0;
    UInt32 length = 0;
    void *content = NULL;
    status = SecKeychainItemCopyContent((SecKeychainItemRef)item, NULL, NULL,
                                        &length, &content);
    CFRelease(item);
    if (status != errSecSuccess) return 0;
    if (content != NULL) {
        secure_wipe(content, length);
        SecKeychainItemFreeContent(NULL, content);
    }
    return 92;
}

int main(int argc, char **argv) {
    if (argc == 2 && strcmp(argv[1], "unauthorized-read") == 0) return unauthorized_read();
    if (argc != 1) return 93;
    (void)atexit(cleanup);
    signal(SIGINT, cleanup_signal); signal(SIGTERM, cleanup_signal);
    cleanup();
    struct result created = run("create", false, true, NULL, 0);
    require(created.code == 0 && created.output == 0, 10);
    struct result first = run("emit-fd", true, false, first_secret, sizeof(first_secret));
    require(first.code == 0 && first.length == 64 && first.output == 0, 11);
    struct result duplicate = run("create", false, true, NULL, 0);
    require(duplicate.code != 0 && duplicate.output == 0, 12);
    struct result second = run("emit-fd", true, false, second_secret, sizeof(second_secret));
    require(second.code == 0 && second.length == 64 && second.output == 0, 13);
    require(memcmp(first_secret, second_secret, 64) == 0, 14);
    struct result unauthorized = run_path(harness, "unauthorized-read", false, true, NULL, 0);
    require(unauthorized.code == 0 && unauthorized.output == 0, 15);
    struct result short_write = run("emit-fd-short-test", true, false,
                                    second_secret, sizeof(second_secret));
    require(short_write.code != 0 && short_write.length == 17 && short_write.output == 0, 16);
    secure_wipe(second_secret, sizeof(second_secret));
    struct result after_short = run("emit-fd", true, false, second_secret, sizeof(second_secret));
    require(after_short.code == 0 && after_short.length == 64 &&
            memcmp(first_secret, second_secret, 64) == 0, 17);
    struct result closed = run("emit-fd", false, true, NULL, 0);
    require(closed.code != 0 && closed.output == 0, 18);
    close(3);
    secure_wipe(second_secret, sizeof(second_secret));
    struct result collision = run("emit-fd", true, false, second_secret, sizeof(second_secret));
    require(collision.code == 0 && collision.length == 64 &&
            memcmp(first_secret, second_secret, 64) == 0, 19);
    struct result deleted = run("delete", false, true, NULL, 0);
    require(deleted.code == 0 && deleted.output == 0, 20);
    secure_wipe(second_secret, sizeof(second_secret));
    struct result missing = run("emit-fd", true, false, second_secret, sizeof(second_secret));
    require(missing.code != 0 && missing.length == 0 && missing.output == 0, 21);
    require(run("delete", false, true, NULL, 0).code != 0, 22);
    cleanup();
    return 0;
}

#pragma clang diagnostic pop
