#include <CoreFoundation/CoreFoundation.h>
#include <Security/Security.h>
#include <arpa/inet.h>
#include <errno.h>
#include <signal.h>
#include <stdint.h>
#include <string.h>
#include <sys/resource.h>
#include <unistd.h>

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"

static const char service_name[] = "com.aoo.db-reconcile-v5-r1.diagnostic";
static const char account_name[] = "k1-create-diagnostic-v5-r1";
static volatile sig_atomic_t created_item = 0;

struct diagnostic_record { int32_t stage; int32_t status; };

__attribute__((noinline)) static void secure_wipe(void *buffer, size_t length) {
    volatile unsigned char *cursor = (volatile unsigned char *)buffer;
    while (length-- > 0) *cursor++ = 0;
}

static CFStringRef cf_string(const char *value) {
    return CFStringCreateWithCString(kCFAllocatorDefault, value, kCFStringEncodingUTF8);
}

static CFMutableDictionaryRef exact_query(Boolean return_ref) {
    CFMutableDictionaryRef query = CFDictionaryCreateMutable(
        kCFAllocatorDefault, 0, &kCFTypeDictionaryKeyCallBacks,
        &kCFTypeDictionaryValueCallBacks);
    CFStringRef service = cf_string(service_name), account = cf_string(account_name);
    if (query == NULL || service == NULL || account == NULL) return NULL;
    CFDictionarySetValue(query, kSecClass, kSecClassGenericPassword);
    CFDictionarySetValue(query, kSecAttrService, service);
    CFDictionarySetValue(query, kSecAttrAccount, account);
    CFDictionarySetValue(query, kSecAttrSynchronizable, kCFBooleanFalse);
    CFDictionarySetValue(query, kSecUseAuthenticationUI, kSecUseAuthenticationUIFail);
    if (return_ref) {
        CFDictionarySetValue(query, kSecReturnRef, kCFBooleanTrue);
        CFDictionarySetValue(query, kSecMatchLimit, kSecMatchLimitOne);
    }
    CFRelease(service); CFRelease(account);
    return query;
}

static void delete_created(void) {
    if (!created_item) return;
    CFMutableDictionaryRef query = exact_query(false);
    if (query != NULL) { (void)SecItemDelete(query); CFRelease(query); }
    created_item = 0;
}

static void signal_cleanup(int signal_number) { delete_created(); _exit(128 + signal_number); }

static int emit_record(int32_t stage, int32_t status) {
    uint32_t record[2] = { htonl((uint32_t)stage), htonl((uint32_t)status) };
    ssize_t written;
    do { written = write(4, record, sizeof(record)); } while (written < 0 && errno == EINTR);
    secure_wipe(record, sizeof(record));
    return written == (ssize_t)sizeof(record) ? 0 : 120;
}

static SecAccessRef exact_access(OSStatus *raw_status) {
    SecTrustedApplicationRef trusted = NULL;
    *raw_status = SecTrustedApplicationCreateFromPath(NULL, &trusted);
    if (*raw_status != errSecSuccess) return NULL;
    const void *values[] = { trusted };
    CFArrayRef applications = CFArrayCreate(kCFAllocatorDefault, values, 1,
                                             &kCFTypeArrayCallBacks);
    CFStringRef label = cf_string("Aoo K1 create diagnostic");
    SecAccessRef access = NULL;
    if (applications == NULL || label == NULL) *raw_status = -3003;
    else *raw_status = SecAccessCreate(label, applications, &access);
    if (label != NULL) CFRelease(label);
    if (applications != NULL) CFRelease(applications);
    CFRelease(trusted);
    return access;
}

int main(void) {
    signal(SIGINT, signal_cleanup); signal(SIGTERM, signal_cleanup);
    struct rlimit limit = { 0, 0 };
    if (setrlimit(RLIMIT_CORE, &limit) != 0) return emit_record(1, -1001);
    CFMutableDictionaryRef preflight = exact_query(true);
    if (preflight == NULL) return emit_record(2, -2001);
    CFTypeRef existing = NULL;
    OSStatus status = SecItemCopyMatching(preflight, &existing);
    CFRelease(preflight);
    if (existing != NULL) CFRelease(existing);
    if (status != errSecItemNotFound) return emit_record(5, status);

    CFMutableDataRef secret = CFDataCreateMutable(kCFAllocatorDefault, 64);
    if (secret == NULL) return emit_record(2, -2002);
    CFDataSetLength(secret, 64);
    UInt8 *bytes = CFDataGetMutableBytePtr(secret);
    if (bytes == NULL) { CFRelease(secret); return emit_record(2, -2003); }
    status = SecRandomCopyBytes(kSecRandomDefault, 64, bytes);
    if (status != errSecSuccess) {
        secure_wipe(bytes, 64); CFRelease(secret); return emit_record(2, status);
    }
    OSStatus access_status = errSecSuccess;
    SecAccessRef access = exact_access(&access_status);
    if (access == NULL || access_status != errSecSuccess) {
        secure_wipe(bytes, 64); CFRelease(secret);
        if (access != NULL) CFRelease(access);
        return emit_record(3, access_status);
    }
    CFMutableDictionaryRef attributes = exact_query(false);
    if (attributes == NULL) {
        secure_wipe(bytes, 64); CFRelease(secret); CFRelease(access);
        return emit_record(2, -2004);
    }
    CFDictionarySetValue(attributes, kSecValueData, secret);
    CFDictionarySetValue(attributes, kSecAttrAccessible,
                         kSecAttrAccessibleWhenUnlockedThisDeviceOnly);
    CFDictionarySetValue(attributes, kSecAttrAccess, access);
    status = SecItemAdd(attributes, NULL);
    secure_wipe(bytes, 64);
    CFRelease(attributes); CFRelease(secret); CFRelease(access);
    if (status != errSecSuccess) return emit_record(4, status);
    created_item = 1;

    CFMutableDictionaryRef verify = exact_query(true);
    CFTypeRef item = NULL;
    status = verify == NULL ? -5001 : SecItemCopyMatching(verify, &item);
    if (verify != NULL) CFRelease(verify);
    if (item != NULL) CFRelease(item);
    int32_t final_stage = status == errSecSuccess ? 0 : 5;
    int32_t final_status = status == errSecSuccess ? 0 : status;
    CFMutableDictionaryRef deletion = exact_query(false);
    OSStatus delete_status = deletion == NULL ? -6001 : SecItemDelete(deletion);
    if (deletion != NULL) CFRelease(deletion);
    created_item = 0;
    if (delete_status != errSecSuccess) { final_stage = 6; final_status = delete_status; }
    return emit_record(final_stage, final_status);
}

#pragma clang diagnostic pop
