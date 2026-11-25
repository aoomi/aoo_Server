#include <CoreFoundation/CoreFoundation.h>
#include <Security/Security.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <string.h>
#include <sys/resource.h>
#include <unistd.h>

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"

#ifdef TEST_ITEM
static const char service[] = "com.aoo.db-reconcile-v5-r1.backup.c-test";
static const char account[] = "db-backup-clone-v5-r1-c-test";
#else
static const char service[] = "com.aoo.db-reconcile-v5-r1.backup";
static const char account[] = "db-backup-clone-v5-r1";
#endif

enum { secret_size = 64, exit_usage = 64, exit_random = 65,
       exit_keychain = 66, exit_duplicate = 67, exit_missing = 68,
       exit_output = 69 };

__attribute__((noinline)) static void secure_wipe(void *buffer, size_t length) {
    volatile unsigned char *cursor = (volatile unsigned char *)buffer;
    while (length-- > 0) *cursor++ = 0;
}

static CFStringRef cf_string(const char *value) {
    return CFStringCreateWithCString(kCFAllocatorDefault, value, kCFStringEncodingUTF8);
}

static CFMutableDictionaryRef base_query(Boolean return_ref) {
    CFMutableDictionaryRef query = CFDictionaryCreateMutable(
        kCFAllocatorDefault, 0, &kCFTypeDictionaryKeyCallBacks,
        &kCFTypeDictionaryValueCallBacks);
    CFStringRef service_value = cf_string(service);
    CFStringRef account_value = cf_string(account);
    if (query == NULL || service_value == NULL || account_value == NULL) _exit(exit_keychain);
    CFDictionarySetValue(query, kSecClass, kSecClassGenericPassword);
    CFDictionarySetValue(query, kSecAttrService, service_value);
    CFDictionarySetValue(query, kSecAttrAccount, account_value);
    CFDictionarySetValue(query, kSecAttrSynchronizable, kCFBooleanFalse);
    CFDictionarySetValue(query, kSecUseAuthenticationUI, kSecUseAuthenticationUIFail);
    if (return_ref) {
        CFDictionarySetValue(query, kSecReturnRef, kCFBooleanTrue);
        CFDictionarySetValue(query, kSecMatchLimit, kSecMatchLimitOne);
    }
    CFRelease(service_value);
    CFRelease(account_value);
    return query;
}

static SecAccessRef helper_only_access(void) {
    SecTrustedApplicationRef trusted = NULL;
    SecAccessRef access = NULL;
    if (SecTrustedApplicationCreateFromPath(NULL, &trusted) != errSecSuccess) return NULL;
    const void *values[] = { trusted };
    CFArrayRef applications = CFArrayCreate(kCFAllocatorDefault, values, 1,
                                             &kCFTypeArrayCallBacks);
    CFStringRef label = cf_string("Aoo DB backup key custody");
    if (applications != NULL && label != NULL)
        (void)SecAccessCreate(label, applications, &access);
    if (label != NULL) CFRelease(label);
    if (applications != NULL) CFRelease(applications);
    CFRelease(trusted);
    return access;
}

static int create_item(void) {
    CFMutableDataRef secret = CFDataCreateMutable(kCFAllocatorDefault, secret_size);
    if (secret == NULL) return exit_keychain;
    CFDataSetLength(secret, secret_size);
    UInt8 *bytes = CFDataGetMutableBytePtr(secret);
    if (bytes == NULL || SecRandomCopyBytes(kSecRandomDefault, secret_size, bytes) != errSecSuccess) {
        if (bytes != NULL) secure_wipe(bytes, secret_size);
        CFRelease(secret);
        return exit_random;
    }
    SecAccessRef access = helper_only_access();
    if (access == NULL) {
        secure_wipe(bytes, secret_size);
        CFRelease(secret);
        return exit_keychain;
    }
    CFMutableDictionaryRef attributes = base_query(false);
    CFDictionarySetValue(attributes, kSecValueData, secret);
    CFDictionarySetValue(attributes, kSecAttrAccessible,
                         kSecAttrAccessibleWhenUnlockedThisDeviceOnly);
    CFDictionarySetValue(attributes, kSecAttrAccess, access);
    OSStatus status = SecItemAdd(attributes, NULL);
    secure_wipe(bytes, secret_size);
    CFRelease(attributes);
    CFRelease(access);
    CFRelease(secret);
    if (status == errSecDuplicateItem) return exit_duplicate;
    return status == errSecSuccess ? 0 : exit_keychain;
}

static int emit_fd(Boolean force_short) {
    CFMutableDictionaryRef query = base_query(true);
    CFTypeRef result = NULL;
    OSStatus status = SecItemCopyMatching(query, &result);
    CFRelease(query);
    if (status == errSecItemNotFound) return exit_missing;
    if (status != errSecSuccess || result == NULL ||
        CFGetTypeID(result) != SecKeychainItemGetTypeID()) {
        if (result != NULL) CFRelease(result);
        return exit_keychain;
    }
    UInt32 length = 0;
    void *content = NULL;
    status = SecKeychainItemCopyContent((SecKeychainItemRef)result, NULL, NULL,
                                        &length, &content);
    CFRelease(result);
    if (status != errSecSuccess || content == NULL || length != secret_size) {
        if (content != NULL) {
            secure_wipe(content, length);
            SecKeychainItemFreeContent(NULL, content);
        }
        return exit_keychain;
    }
    if (fcntl(3, F_GETFD) == -1) {
        secure_wipe(content, length);
        SecKeychainItemFreeContent(NULL, content);
        return exit_output;
    }
    for (;;) {
#ifdef TEST_ITEM
        size_t requested = force_short ? 17U : (size_t)length;
#else
        (void)force_short;
        size_t requested = (size_t)length;
#endif
        ssize_t written = write(3, content, requested);
        if (written == (ssize_t)length) break;
        if (written < 0 && errno == EINTR) continue;
        secure_wipe(content, length);
        SecKeychainItemFreeContent(NULL, content);
        return exit_output;
    }
    secure_wipe(content, length);
    SecKeychainItemFreeContent(NULL, content);
    return 0;
}

static int delete_item(void) {
    CFMutableDictionaryRef query = base_query(false);
    OSStatus status = SecItemDelete(query);
    CFRelease(query);
    if (status == errSecItemNotFound) return exit_missing;
    return status == errSecSuccess ? 0 : exit_keychain;
}

int main(int argc, char **argv) {
    struct rlimit limit = { 0, 0 };
    if (setrlimit(RLIMIT_CORE, &limit) != 0) return exit_keychain;
    signal(SIGPIPE, SIG_IGN);
    if (argc != 2) return exit_usage;
    if (strcmp(argv[1], "create") == 0) return create_item();
    if (strcmp(argv[1], "emit-fd") == 0) return emit_fd(false);
#ifdef TEST_ITEM
    if (strcmp(argv[1], "emit-fd-short-test") == 0) return emit_fd(true);
#endif
    if (strcmp(argv[1], "delete") == 0) return delete_item();
    return exit_usage;
}

#pragma clang diagnostic pop
