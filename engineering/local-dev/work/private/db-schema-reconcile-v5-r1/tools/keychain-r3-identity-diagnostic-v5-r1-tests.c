#include <CoreFoundation/CoreFoundation.h>
#include <Security/Security.h>
#include <arpa/inet.h>
#include <spawn.h>
#include <stdint.h>
#include <stdlib.h>
#include <sys/wait.h>
#include <unistd.h>

extern char **environ;

#ifndef K1_DIAGNOSTIC_CHILD_PATH
#error "K1_DIAGNOSTIC_CHILD_PATH must name the fresh diagnostic child"
#else
static const char binary[] = K1_DIAGNOSTIC_CHILD_PATH;
static const char service_name[] = "com.aoo.db-reconcile-v5-r1.backup.c-test";
static const char account_name[] = "db-backup-clone-v5-r1-c-test";

static int item_absent(void) {
    CFMutableDictionaryRef query = CFDictionaryCreateMutable(
        kCFAllocatorDefault, 0, &kCFTypeDictionaryKeyCallBacks,
        &kCFTypeDictionaryValueCallBacks);
    CFStringRef service = CFStringCreateWithCString(kCFAllocatorDefault, service_name,
                                                     kCFStringEncodingUTF8);
    CFStringRef account = CFStringCreateWithCString(kCFAllocatorDefault, account_name,
                                                     kCFStringEncodingUTF8);
    if (query == NULL || service == NULL || account == NULL) return 0;
    CFDictionarySetValue(query, kSecClass, kSecClassGenericPassword);
    CFDictionarySetValue(query, kSecAttrService, service);
    CFDictionarySetValue(query, kSecAttrAccount, account);
    CFDictionarySetValue(query, kSecAttrSynchronizable, kCFBooleanFalse);
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
    CFDictionarySetValue(query, kSecUseAuthenticationUI, kSecUseAuthenticationUIFail);
#pragma clang diagnostic pop
    CFDictionarySetValue(query, kSecReturnRef, kCFBooleanTrue);
    CFDictionarySetValue(query, kSecMatchLimit, kSecMatchLimitOne);
    CFTypeRef item = NULL;
    OSStatus status = SecItemCopyMatching(query, &item);
    if (item != NULL) CFRelease(item);
    CFRelease(query);
    CFRelease(service);
    CFRelease(account);
    return status == errSecItemNotFound;
}

int main(void) {
    if (!item_absent()) return 10;
    int record_pipe[2];
    int output_pipe[2];
    if (pipe(record_pipe) != 0 || pipe(output_pipe) != 0) return 11;
    posix_spawn_file_actions_t actions;
    if (posix_spawn_file_actions_init(&actions) != 0) return 12;
    (void)posix_spawn_file_actions_addclose(&actions, record_pipe[0]);
    (void)posix_spawn_file_actions_addclose(&actions, output_pipe[0]);
    (void)posix_spawn_file_actions_adddup2(&actions, record_pipe[1], 4);
    (void)posix_spawn_file_actions_adddup2(&actions, output_pipe[1], STDOUT_FILENO);
    (void)posix_spawn_file_actions_adddup2(&actions, output_pipe[1], STDERR_FILENO);
    if (record_pipe[1] != 4) (void)posix_spawn_file_actions_addclose(&actions, record_pipe[1]);
    (void)posix_spawn_file_actions_addclose(&actions, output_pipe[1]);
    char *const argv[] = {(char *)binary, (char *)"create", NULL};
    pid_t pid = 0;
    int spawned = posix_spawn(&pid, binary, &actions, NULL, argv, environ);
    posix_spawn_file_actions_destroy(&actions);
    close(record_pipe[1]);
    close(output_pipe[1]);
    if (spawned != 0) return 13;

    uint32_t record[2] = {0, 0};
    size_t received = 0;
    while (received < sizeof(record)) {
        ssize_t count = read(record_pipe[0], (unsigned char *)record + received,
                             sizeof(record) - received);
        if (count <= 0) break;
        received += (size_t)count;
    }
    unsigned char extra = 0;
    int has_extra = read(record_pipe[0], &extra, 1) > 0;
    close(record_pipe[0]);
    unsigned char output[64];
    size_t output_size = 0;
    ssize_t count;
    while ((count = read(output_pipe[0], output, sizeof(output))) > 0)
        output_size += (size_t)count;
    close(output_pipe[0]);
    int wait_status = 0;
    if (waitpid(pid, &wait_status, 0) != pid) return 14;
    if (received != 8 || has_extra || output_size != 0) return 15;
    if (!WIFEXITED(wait_status) || WEXITSTATUS(wait_status) != 0) return 16;
    int32_t stage = (int32_t)ntohl(record[0]);
    int32_t raw_status = (int32_t)ntohl(record[1]);
    if (!(stage == 0 || (stage >= 1 && stage <= 6))) return 17;
    if (stage == 0 && raw_status != 0) return 18;
    if (!item_absent()) return 19;
    ssize_t forwarded = write(4, record, sizeof(record));
    return forwarded == (ssize_t)sizeof(record) ? 0 : 20;
}
#endif
