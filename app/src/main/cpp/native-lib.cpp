#include <jni.h>
#include <android/log.h>
extern "C" {
#include <php.h>
#include <php_embed.h>
#include <zend_compile.h>
#include <zend_execute.h>
#include <main/php_main.h>
}
#include <mutex>
#include <string>
#include <vector>
#include <cstring>
#include <cstdlib>
#include <unistd.h>
#include <netdb.h>
#include <netinet/in.h>
#include <arpa/inet.h>
#include <sys/socket.h>

#define LOG_TAG "OreshnikPHP"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

extern "C" {
// PHPAndro's PHP build needs these compatibility entry points on Android.
__attribute__((used)) void zif_dns_check_record(INTERNAL_FUNCTION_PARAMETERS) { RETURN_FALSE; }
__attribute__((used)) void zif_dns_get_mx(INTERNAL_FUNCTION_PARAMETERS) { RETURN_FALSE; }
__attribute__((used)) void zif_dns_get_record(INTERNAL_FUNCTION_PARAMETERS) { RETURN_FALSE; }

__attribute__((used)) void zif_gethostbyname(INTERNAL_FUNCTION_PARAMETERS) {
    char *hostname = nullptr;
    size_t hostnameLength = 0;
    if (zend_parse_parameters(ZEND_NUM_ARGS(), "s", &hostname, &hostnameLength) == FAILURE) RETURN_FALSE;
    addrinfo hints{};
    hints.ai_family = AF_INET;
    addrinfo *addresses = nullptr;
    if (getaddrinfo(hostname, nullptr, &hints, &addresses) != 0 || addresses == nullptr) RETURN_FALSE;
    char address[INET_ADDRSTRLEN] = {0};
    auto *ipv4 = reinterpret_cast<sockaddr_in *>(addresses->ai_addr);
    const char *converted = inet_ntop(AF_INET, &ipv4->sin_addr, address, sizeof(address));
    freeaddrinfo(addresses);
    if (converted == nullptr) RETURN_FALSE;
    RETURN_STRING(address);
}

__attribute__((used)) void zif_gethostbynamel(INTERNAL_FUNCTION_PARAMETERS) {
    char *hostname = nullptr;
    size_t hostnameLength = 0;
    if (zend_parse_parameters(ZEND_NUM_ARGS(), "s", &hostname, &hostnameLength) == FAILURE) RETURN_FALSE;
    addrinfo hints{};
    hints.ai_family = AF_INET;
    addrinfo *addresses = nullptr;
    if (getaddrinfo(hostname, nullptr, &hints, &addresses) != 0 || addresses == nullptr) RETURN_FALSE;
    array_init(return_value);
    for (addrinfo *entry = addresses; entry != nullptr; entry = entry->ai_next) {
        if (entry->ai_family != AF_INET) continue;
        char address[INET_ADDRSTRLEN] = {0};
        auto *ipv4 = reinterpret_cast<sockaddr_in *>(entry->ai_addr);
        if (inet_ntop(AF_INET, &ipv4->sin_addr, address, sizeof(address)) != nullptr) {
            add_next_index_string(return_value, address);
        }
    }
    freeaddrinfo(addresses);
}

__attribute__((used)) void zif_gethostbyaddr(INTERNAL_FUNCTION_PARAMETERS) {
    char *addressText = nullptr;
    size_t addressLength = 0;
    if (zend_parse_parameters(ZEND_NUM_ARGS(), "s", &addressText, &addressLength) == FAILURE) RETURN_FALSE;
    sockaddr_in address{};
    address.sin_family = AF_INET;
    if (inet_pton(AF_INET, addressText, &address.sin_addr) != 1) RETURN_FALSE;
    char hostname[NI_MAXHOST] = {0};
    if (getnameinfo(reinterpret_cast<sockaddr *>(&address), sizeof(address), hostname, sizeof(hostname),
                    nullptr, 0, NI_NAMEREQD) != 0) RETURN_FALSE;
    RETURN_STRING(hostname);
}

const char *sqlite3_column_table_name(void *statement, int column) { return nullptr; }
}

static std::mutex gPhpMutex;

// Embedded PHP mutates process-wide environment variables. Restore the host app's
// environment after every request so later shell/build tools do not inherit Composer
// or project-specific HOME/PATH settings.
class ScopedEnvironmentValue {
public:
    explicit ScopedEnvironmentValue(const char *name) : name_(name) {
        const char *current = std::getenv(name);
        wasSet_ = current != nullptr;
        if (wasSet_) value_ = current;
    }

    ~ScopedEnvironmentValue() {
        if (wasSet_) {
            setenv(name_.c_str(), value_.c_str(), 1);
        } else {
            unsetenv(name_.c_str());
        }
    }

    ScopedEnvironmentValue(const ScopedEnvironmentValue &) = delete;
    ScopedEnvironmentValue &operator=(const ScopedEnvironmentValue &) = delete;

private:
    std::string name_;
    std::string value_;
    bool wasSet_ = false;
};

static size_t oreshnik_ub_write(const char *, size_t length) {
    return length;
}

static bool install_cli_compatibility() {
    // php_embed_init() normally exposes PHP_SAPI="embed". Composer and Laravel's
    // Symfony Console integration expect CLI semantics and the STDIN/STDOUT/STDERR
    // stream constants. Route console output through php://output so JNI captures it.
    static constexpr char bootstrap[] =
        "if (!defined('STDIN')) define('STDIN', fopen('php://memory', 'r'));"
        "if (!defined('STDOUT')) define('STDOUT', fopen('php://output', 'w'));"
        "if (!defined('STDERR')) define('STDERR', fopen('php://output', 'w'));"
        "$_SERVER['SCRIPT_FILENAME'] = $_SERVER['argv'][0] ?? '';"
        "$_SERVER['SCRIPT_NAME'] = $_SERVER['SCRIPT_FILENAME'];"
        "$_SERVER['PHP_SELF'] = $_SERVER['SCRIPT_NAME'];"
        "$_SERVER['PWD'] = getcwd() ?: '';"
        "$_SERVER['DOCUMENT_ROOT'] = $_SERVER['PWD'];";
    return zend_eval_string(bootstrap, nullptr, "Oreshnik CLI compatibility bootstrap") == SUCCESS;
}

static void set_cli_arguments(const char *scriptPath, const std::vector<std::string> &arguments) {
    zval argvValue;
    array_init(&argvValue);
    add_next_index_string(&argvValue, scriptPath);
    for (const auto &argument : arguments) {
        add_next_index_stringl(&argvValue, argument.data(), argument.size());
    }
    const zend_long argc = static_cast<zend_long>(arguments.size() + 1);
    zend_hash_str_update(&EG(symbol_table), "argv", sizeof("argv") - 1, &argvValue);

    zval argcValue;
    ZVAL_LONG(&argcValue, argc);
    zend_hash_str_update(&EG(symbol_table), "argc", sizeof("argc") - 1, &argcValue);

    zval *server = zend_hash_str_find(&EG(symbol_table), "_SERVER", sizeof("_SERVER") - 1);
    if (server == nullptr || Z_TYPE_P(server) != IS_ARRAY) {
        zval serverValue;
        array_init(&serverValue);
        zend_hash_str_update(&EG(symbol_table), "_SERVER", sizeof("_SERVER") - 1, &serverValue);
        server = zend_hash_str_find(&EG(symbol_table), "_SERVER", sizeof("_SERVER") - 1);
    }
    zval *globalArgv = zend_hash_str_find(&EG(symbol_table), "argv", sizeof("argv") - 1);
    if (server != nullptr && globalArgv != nullptr) {
        zval serverArgv;
        ZVAL_COPY(&serverArgv, globalArgv);
        zend_hash_str_update(Z_ARRVAL_P(server), "argv", sizeof("argv") - 1, &serverArgv);
        zval serverArgc;
        ZVAL_LONG(&serverArgc, argc);
        zend_hash_str_update(Z_ARRVAL_P(server), "argc", sizeof("argc") - 1, &serverArgc);
    }
}

extern "C"
JNIEXPORT jstring JNICALL
Java_com_cndrih_oreshnik_tools_PhpRunner_runPhpFile(
    JNIEnv *env, jobject,
    jstring jPath, jstring jIniPath, jstring jWorkingDirectory,
    jstring jHomeDirectory, jobjectArray jArguments
) {
    std::lock_guard<std::mutex> lock(gPhpMutex);
    const char *pathChars = env->GetStringUTFChars(jPath, nullptr);
    const char *iniChars = env->GetStringUTFChars(jIniPath, nullptr);
    const char *workingChars = env->GetStringUTFChars(jWorkingDirectory, nullptr);
    const char *homeChars = env->GetStringUTFChars(jHomeDirectory, nullptr);
    if (pathChars == nullptr || iniChars == nullptr || workingChars == nullptr || homeChars == nullptr) {
        if (pathChars) env->ReleaseStringUTFChars(jPath, pathChars);
        if (iniChars) env->ReleaseStringUTFChars(jIniPath, iniChars);
        if (workingChars) env->ReleaseStringUTFChars(jWorkingDirectory, workingChars);
        if (homeChars) env->ReleaseStringUTFChars(jHomeDirectory, homeChars);
        return env->NewStringUTF("EXIT:1\nUnable to read PHP runtime paths");
    }

    std::string path(pathChars);
    std::string iniPath(iniChars);
    std::string workingDirectory(workingChars);
    std::string homeDirectory(homeChars);
    env->ReleaseStringUTFChars(jPath, pathChars);
    env->ReleaseStringUTFChars(jIniPath, iniChars);
    env->ReleaseStringUTFChars(jWorkingDirectory, workingChars);
    env->ReleaseStringUTFChars(jHomeDirectory, homeChars);

    char previousDirectory[4096] = {0};
    if (getcwd(previousDirectory, sizeof(previousDirectory)) == nullptr || chdir(workingDirectory.c_str()) != 0) {
        return env->NewStringUTF("EXIT:1\nUnable to switch to the selected project directory");
    }
    ScopedEnvironmentValue previousHome("HOME");
    ScopedEnvironmentValue previousComposerHome("COMPOSER_HOME");
    ScopedEnvironmentValue previousTempDirectory("TMPDIR");
    ScopedEnvironmentValue previousPath("PATH");
    const std::string composerHome = homeDirectory + "/.composer";
    const std::string tempDirectory = homeDirectory + "/tmp";
    setenv("HOME", homeDirectory.c_str(), 1);
    setenv("COMPOSER_HOME", composerHome.c_str(), 1);
    setenv("TMPDIR", tempDirectory.c_str(), 1);

    // Composer may need an external ZIP extractor when ext-zip is not bundled.
    // Expose only Oreshnik's app-private runtime utilities, then preserve Android's
    // normal system PATH. This lets Composer resolve the bundled 7zz binary.
    const std::size_t iniDirectoryEnd = iniPath.find_last_of('/');
    const std::size_t runtimeDirectoryEnd = iniDirectoryEnd == std::string::npos || iniDirectoryEnd == 0
        ? std::string::npos
        : iniPath.find_last_of('/', iniDirectoryEnd - 1);
    if (iniDirectoryEnd != std::string::npos && runtimeDirectoryEnd != std::string::npos &&
        iniPath.substr(runtimeDirectoryEnd + 1, iniDirectoryEnd - runtimeDirectoryEnd - 1) == "php") {
        const std::string runtimeRoot = iniPath.substr(0, runtimeDirectoryEnd);
        const std::string runtimeBin = runtimeRoot + "/network/bin";
        const char *existingPath = std::getenv("PATH");
        std::string childPath = runtimeBin;
        if (existingPath != nullptr && existingPath[0] != '\0') {
            childPath += ":" + std::string(existingPath);
        } else {
            childPath += ":/system/bin:/vendor/bin";
        }
        setenv("PATH", childPath.c_str(), 1);
    }

    std::vector<std::string> arguments;
    const jsize argumentCount = jArguments == nullptr ? 0 : env->GetArrayLength(jArguments);
    arguments.reserve(static_cast<size_t>(argumentCount));
    for (jsize i = 0; i < argumentCount; ++i) {
        auto value = static_cast<jstring>(env->GetObjectArrayElement(jArguments, i));
        if (value == nullptr) {
            arguments.emplace_back();
            continue;
        }
        const char *chars = env->GetStringUTFChars(value, nullptr);
        arguments.emplace_back(chars == nullptr ? "" : chars);
        if (chars) env->ReleaseStringUTFChars(value, chars);
        env->DeleteLocalRef(value);
    }

    // php_embed_init must receive a real argc/argv vector. Updating PHP's global
    // $argv/$argc after initialization is not enough: Symfony Console and Composer
    // also read SAPI request_info.argv/argc when deciding how to parse CLI options.
    std::vector<std::string> phpArgumentStorage;
    phpArgumentStorage.reserve(arguments.size() + 1);
    // argv[0] is the embedded PHP executable identity; the SAPI request argv begins
    // at the script path, matching the post-option-parsing layout of the CLI SAPI.
    phpArgumentStorage.emplace_back("php");
    phpArgumentStorage.emplace_back(path);
    for (const auto &argument : arguments) {
        phpArgumentStorage.emplace_back(argument);
    }
    std::vector<char *> phpArgv;
    phpArgv.reserve(phpArgumentStorage.size());
    for (auto &argument : phpArgumentStorage) {
        phpArgv.push_back(argument.data());
    }

    // Keep the embed SAPI implementation but advertise CLI semantics to PHP packages
    // that gate console behavior on PHP_SAPI.
    php_embed_module.name = "cli";
    php_embed_module.pretty_name = "Oreshnik embedded PHP CLI";
    php_embed_module.php_ini_path_override = const_cast<char *>(iniPath.c_str());
    php_embed_module.ub_write = oreshnik_ub_write;
    if (php_embed_init(static_cast<int>(phpArgv.size()), phpArgv.data()) == FAILURE) {
        LOGE("php_embed_init failed for %s", path.c_str());
        php_embed_shutdown();
        chdir(previousDirectory);
        return env->NewStringUTF("EXIT:1\nPHP runtime initialization failed");
    }

    SG(request_info).argc = static_cast<int>(phpArgv.size()) - 1;
    SG(request_info).argv = phpArgv.data() + 1;
    set_cli_arguments(path.c_str(), arguments);
    php_output_start_user(nullptr, 0, PHP_OUTPUT_HANDLER_STDFLAGS);
    if (!install_cli_compatibility()) {
        php_output_discard();
        php_output_end_all();
        php_embed_shutdown();
        chdir(previousDirectory);
        return env->NewStringUTF("EXIT:1\\nUnable to initialize PHP CLI-compatible streams");
    }

    zend_file_handle fileHandle;
    std::memset(&fileHandle, 0, sizeof(fileHandle));
    fileHandle.filename = zend_string_init(path.c_str(), path.size(), 0);
    fileHandle.type = ZEND_HANDLE_FILENAME;

    // Match the CLI SAPI: skip the shebang line in Composer's PHP entrypoint.
    CG(skip_shebang) = 1;
    // A fresh embedded request must begin with the CLI default success status. Without
    // this reset, a previous in-process PHP request can leak its exit status into Composer
    // commands that otherwise complete normally.
    EG(exit_status) = 0;
    const bool executionSucceeded = php_execute_script(&fileHandle);
    const int exitCode = executionSucceeded ? EG(exit_status) : 1;

    zval outputValue;
    ZVAL_UNDEF(&outputValue);
    std::string output;
    if (php_output_get_contents(&outputValue) == SUCCESS && Z_TYPE(outputValue) == IS_STRING) {
        output.assign(Z_STRVAL(outputValue), Z_STRLEN(outputValue));
    }
    php_output_discard();
    php_output_end_all();
    if (!Z_ISUNDEF(outputValue)) zval_ptr_dtor(&outputValue);
    zend_string_release(fileHandle.filename);
    php_embed_shutdown();
    chdir(previousDirectory);

    std::string result = "EXIT:" + std::to_string(exitCode) + "\n" + output;
    return env->NewStringUTF(result.c_str());
}
