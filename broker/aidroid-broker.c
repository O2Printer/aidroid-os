#define _GNU_SOURCE

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/limits.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/swap.h>
#include <sys/time.h>
#include <sys/types.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

#define SOCKET_PATH "/dev/socket/aidroid-broker"
#define PACKAGE_LIST "/data/system/packages.list"
#define PACKAGE_NAME "org.aidroid.shell"
#define MANIFEST_LIMIT 12000
#define RESPONSE_LIMIT 16384
#define REQUEST_LIMIT 64

static int append_text(char *buffer, size_t capacity, size_t *length,
                       const char *text) {
    size_t text_length = strlen(text);
    if (*length + text_length >= capacity) {
        return -1;
    }
    memcpy(buffer + *length, text, text_length);
    *length += text_length;
    buffer[*length] = '\0';
    return 0;
}

static int append_format(char *buffer, size_t capacity, size_t *length,
                         const char *format, const char *first,
                         const char *second, const char *third) {
    char line[512];
    int written = snprintf(line, sizeof(line), format, first, second, third);
    if (written < 0 || (size_t)written >= sizeof(line)) {
        return -1;
    }
    return append_text(buffer, capacity, length, line);
}

static int find_app_uid(uid_t *app_uid) {
    FILE *packages = fopen(PACKAGE_LIST, "r");
    if (packages == NULL) {
        return -1;
    }

    char line[1024];
    while (fgets(line, sizeof(line), packages) != NULL) {
        char package[256];
        unsigned int uid;
        if (sscanf(line, "%255s %u", package, &uid) == 2 &&
            strcmp(package, PACKAGE_NAME) == 0 && uid != 0) {
            *app_uid = (uid_t)uid;
            fclose(packages);
            return 0;
        }
    }
    fclose(packages);
    errno = ENOENT;
    return -1;
}

static int read_small_file(const char *path, char *buffer, size_t capacity) {
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) {
        return -1;
    }
    ssize_t count = read(fd, buffer, capacity - 1);
    if (count < 0) {
        int saved_errno = errno;
        close(fd);
        errno = saved_errno;
        return -1;
    }
    close(fd);
    buffer[count] = '\0';
    buffer[strcspn(buffer, "\r\n")] = '\0';
    return 0;
}

static int action_read_manifest(char *response, size_t capacity) {
    int storage_fd = open("/storage", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (storage_fd < 0) {
        return snprintf(response, capacity, "ERROR: cannot open /storage: %s\n",
                        strerror(errno));
    }
    DIR *storage = fdopendir(storage_fd);
    if (storage == NULL) {
        int saved_errno = errno;
        close(storage_fd);
        errno = saved_errno;
        return snprintf(response, capacity, "ERROR: cannot open /storage: %s\n",
                        strerror(errno));
    }

    struct dirent *entry;
    while ((entry = readdir(storage)) != NULL) {
        if (entry->d_name[0] == '.' || strcmp(entry->d_name, "emulated") == 0 ||
            strcmp(entry->d_name, "self") == 0) {
            continue;
        }
        int volume_fd = openat(dirfd(storage), entry->d_name,
                               O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
        if (volume_fd < 0) {
            continue;
        }
        int data_fd = openat(volume_fd, "Aidroid_Data",
                             O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
        close(volume_fd);
        if (data_fd < 0) {
            continue;
        }
        int fd = openat(data_fd, "hw_manifest.log",
                        O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
        close(data_fd);
        if (fd < 0) {
            continue;
        }
        struct stat info;
        if (fstat(fd, &info) != 0 || !S_ISREG(info.st_mode)) {
            close(fd);
            continue;
        }
        ssize_t count = read(fd, response, MANIFEST_LIMIT);
        if (count < 0) {
            int saved_errno = errno;
            close(fd);
            closedir(storage);
            errno = saved_errno;
            return snprintf(response, capacity, "ERROR: cannot read manifest: %s\n",
                            strerror(errno));
        }
        close(fd);
        size_t used = (size_t)count;
        if (used >= capacity) {
            used = capacity - 1;
        }
        response[used] = '\0';
        if (used == MANIFEST_LIMIT) {
            append_text(response, capacity, &used,
                        "\n[truncated by aidroid-broker]\n");
        }
        closedir(storage);
        return (int)used;
    }
    closedir(storage);
    return snprintf(response, capacity,
                    "No Aidroid_Data/hw_manifest.log is mounted.\n");
}

static int action_refresh_wifi(char *response, size_t capacity) {
    DIR *interfaces = opendir("/sys/class/net");
    if (interfaces == NULL) {
        return snprintf(response, capacity, "ERROR: cannot inspect network devices: %s\n",
                        strerror(errno));
    }

    size_t used = 0;
    if (append_text(response, capacity, &used,
                    "Wi-Fi status (read-only; no scan or association):\n") != 0) {
        closedir(interfaces);
        return -1;
    }
    struct dirent *entry;
    unsigned int found = 0;
    while ((entry = readdir(interfaces)) != NULL) {
        if (entry->d_name[0] == '.') {
            continue;
        }
        char wireless_path[PATH_MAX];
        int path_length = snprintf(wireless_path, sizeof(wireless_path),
                                   "/sys/class/net/%s/wireless", entry->d_name);
        struct stat info;
        if (path_length < 0 || (size_t)path_length >= sizeof(wireless_path) ||
            stat(wireless_path, &info) != 0) {
            continue;
        }

        char operstate_path[PATH_MAX];
        char carrier_path[PATH_MAX];
        char state[64] = "unknown";
        char carrier[64] = "unknown";
        snprintf(operstate_path, sizeof(operstate_path),
                 "/sys/class/net/%s/operstate", entry->d_name);
        snprintf(carrier_path, sizeof(carrier_path),
                 "/sys/class/net/%s/carrier", entry->d_name);
        read_small_file(operstate_path, state, sizeof(state));
        read_small_file(carrier_path, carrier, sizeof(carrier));
        if (append_format(response, capacity, &used,
                          "interface=%s state=%s carrier=%s\n",
                          entry->d_name, state, carrier) != 0) {
            closedir(interfaces);
            return -1;
        }
        found++;
    }
    closedir(interfaces);
    if (found == 0 &&
        append_text(response, capacity, &used, "No wireless interfaces found.\n") != 0) {
        return -1;
    }
    return (int)used;
}

static int read_total_memory_kb(uint64_t *total_kb) {
    FILE *memory = fopen("/proc/meminfo", "r");
    if (memory == NULL) {
        return -1;
    }
    char line[256];
    while (fgets(line, sizeof(line), memory) != NULL) {
        unsigned long long value;
        if (sscanf(line, "MemTotal: %llu kB", &value) == 1) {
            *total_kb = (uint64_t)value;
            fclose(memory);
            return 0;
        }
    }
    fclose(memory);
    errno = EINVAL;
    return -1;
}

static int zram_is_active(void) {
    FILE *swaps = fopen("/proc/swaps", "r");
    if (swaps == NULL) {
        return -1;
    }
    char line[512];
    while (fgets(line, sizeof(line), swaps) != NULL) {
        char device[256];
        if (sscanf(line, "%255s", device) == 1 &&
            (strcmp(device, "/dev/block/zram0") == 0 ||
             strcmp(device, "/dev/zram0") == 0)) {
            fclose(swaps);
            return 1;
        }
    }
    fclose(swaps);
    return 0;
}

static int write_sysfs_value(const char *path, const char *value) {
    int fd = open(path, O_WRONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) {
        return -1;
    }
    size_t length = strlen(value);
    ssize_t written = write(fd, value, length);
    if (written != (ssize_t)length) {
        int saved_errno = errno;
        close(fd);
        if (written >= 0) {
            errno = EIO;
        } else {
            errno = saved_errno;
        }
        return -1;
    }
    close(fd);
    return 0;
}

static int run_mkswap(void) {
    pid_t child = fork();
    if (child < 0) {
        return -1;
    }
    if (child == 0) {
        char *const arguments[] = {
            (char *)"/system/bin/mkswap",
            (char *)"/dev/block/zram0",
            NULL
        };
        execv(arguments[0], arguments);
        _exit(127);
    }
    int status;
    while (waitpid(child, &status, 0) < 0) {
        if (errno != EINTR) {
            return -1;
        }
    }
    if (!WIFEXITED(status) || WEXITSTATUS(status) != 0) {
        errno = EIO;
        return -1;
    }
    return 0;
}

static int action_apply_zram(char *response, size_t capacity) {
    uint64_t total_kb;
    if (read_total_memory_kb(&total_kb) != 0) {
        return snprintf(response, capacity, "ERROR: cannot read system memory: %s\n",
                        strerror(errno));
    }
    if (total_kb >= 4ULL * 1024ULL * 1024ULL) {
        return snprintf(response, capacity,
                        "Skipped: ZRAM policy applies only below 4 GB RAM.\n");
    }
    int active = zram_is_active();
    if (active < 0) {
        return snprintf(response, capacity, "ERROR: cannot inspect active swap: %s\n",
                        strerror(errno));
    }
    if (active == 1) {
        return snprintf(response, capacity, "ZRAM is already active.\n");
    }
    char configured_size[64];
    if (read_small_file("/sys/block/zram0/disksize", configured_size,
                        sizeof(configured_size)) != 0) {
        return snprintf(response, capacity,
                        "ERROR: cannot read zram0 size: %s\n",
                        strerror(errno));
    }
    char *size_end;
    errno = 0;
    unsigned long long current_size = strtoull(configured_size, &size_end, 10);
    if (errno != 0 || size_end == configured_size || *size_end != '\0') {
        return snprintf(response, capacity, "ERROR: invalid zram0 size value.\n");
    }
    if (configured_size[0] < '0' || configured_size[0] > '9') {
        return snprintf(response, capacity, "ERROR: invalid zram0 size value.\n");
    }
    if (current_size != 0) {
        return snprintf(response, capacity,
                        "ZRAM is configured but inactive; no changes were made.\n");
    }

    const uint64_t zram_bytes = total_kb * 1536ULL;
    char size_value[64];
    int size_length = snprintf(size_value, sizeof(size_value), "%llu",
                               (unsigned long long)zram_bytes);
    if (size_length < 0 || (size_t)size_length >= sizeof(size_value)) {
        return snprintf(response, capacity, "ERROR: invalid ZRAM size.\n");
    }
    if (write_sysfs_value("/sys/block/zram0/disksize", size_value) != 0) {
        return snprintf(response, capacity, "ERROR: cannot size zram0: %s\n",
                        strerror(errno));
    }
    if (run_mkswap() != 0) {
        return snprintf(response, capacity, "ERROR: mkswap failed: %s\n",
                        strerror(errno));
    }
    if (swapon("/dev/block/zram0",
               SWAP_FLAG_PREFER | (100 << SWAP_FLAG_PRIO_SHIFT)) != 0) {
        return snprintf(response, capacity, "ERROR: swapon failed: %s\n",
                        strerror(errno));
    }
    return snprintf(response, capacity,
                    "ZRAM active: %llu KiB for %llu KiB RAM.\n",
                    (unsigned long long)(zram_bytes / 1024ULL),
                    (unsigned long long)total_kb);
}

static int read_request(int client, char *request, size_t capacity) {
    size_t used = 0;
    while (used + 1 < capacity) {
        char character;
        ssize_t count = recv(client, &character, 1, 0);
        if (count < 0) {
            if (errno == EINTR) {
                continue;
            }
            return -1;
        }
        if (count == 0) {
            errno = ECONNRESET;
            return -1;
        }
        if (character == '\n') {
            request[used] = '\0';
            return 0;
        }
        if (character == '\r' || character == '\0') {
            errno = EINVAL;
            return -1;
        }
        request[used++] = character;
    }
    errno = EMSGSIZE;
    return -1;
}

static int send_response(int client, const char *response, size_t length) {
    size_t sent = 0;
    while (sent < length) {
        ssize_t count = send(client, response + sent, length - sent, MSG_NOSIGNAL);
        if (count < 0) {
            if (errno == EINTR) {
                continue;
            }
            return -1;
        }
        if (count == 0) {
            errno = EPIPE;
            return -1;
        }
        sent += (size_t)count;
    }
    return 0;
}

static void handle_client(int client, uid_t app_uid) {
    struct timeval timeout = { .tv_sec = 5, .tv_usec = 0 };
    if (setsockopt(client, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) != 0 ||
        setsockopt(client, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout)) != 0) {
        perror("aidroid-broker: set client timeout");
        return;
    }
    struct ucred credentials;
    socklen_t credentials_length = sizeof(credentials);
    if (getsockopt(client, SOL_SOCKET, SO_PEERCRED, &credentials,
                   &credentials_length) != 0 ||
        credentials.uid != app_uid) {
        const char message[] = "ERROR: AidroidShell identity required.\n";
        send_response(client, message, sizeof(message) - 1);
        return;
    }

    char request[REQUEST_LIMIT];
    if (read_request(client, request, sizeof(request)) != 0) {
        const char message[] = "ERROR: invalid request.\n";
        send_response(client, message, sizeof(message) - 1);
        return;
    }
    char response[RESPONSE_LIMIT];
    int length;
    if (strcmp(request, "read_manifest") == 0) {
        length = action_read_manifest(response, sizeof(response));
    } else if (strcmp(request, "refresh_wifi") == 0) {
        length = action_refresh_wifi(response, sizeof(response));
    } else if (strcmp(request, "apply_zram") == 0) {
        length = action_apply_zram(response, sizeof(response));
    } else {
        length = snprintf(response, sizeof(response), "ERROR: action is not allowed.\n");
    }
    if (length < 0 || (size_t)length >= sizeof(response)) {
        const char message[] = "ERROR: response exceeded its limit.\n";
        send_response(client, message, sizeof(message) - 1);
        return;
    }
    if (send_response(client, response, (size_t)length) != 0) {
        perror("aidroid-broker: send response");
    }
}

int main(void) {
    if (geteuid() != 0) {
        fprintf(stderr, "aidroid-broker must run as root\n");
        return 1;
    }

    uid_t app_uid;
    int uid_found = 0;
    for (unsigned int attempts = 0; attempts < 60; attempts++) {
        if (find_app_uid(&app_uid) == 0) {
            uid_found = 1;
            break;
        }
        if (errno != ENOENT) {
            perror("aidroid-broker: read package list");
        }
        sleep(1);
    }
    if (!uid_found) {
        fprintf(stderr, "aidroid-broker: AidroidShell package UID not found\n");
        return 1;
    }

    struct stat existing;
    if (lstat(SOCKET_PATH, &existing) == 0) {
        fprintf(stderr, "aidroid-broker: socket path already exists\n");
        return 1;
    }
    if (errno != ENOENT) {
        perror("aidroid-broker: inspect socket path");
        return 1;
    }

    int server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (server < 0) {
        perror("aidroid-broker: socket");
        return 1;
    }
    struct sockaddr_un address;
    memset(&address, 0, sizeof(address));
    address.sun_family = AF_UNIX;
    if (snprintf(address.sun_path, sizeof(address.sun_path), "%s", SOCKET_PATH) >=
        (int)sizeof(address.sun_path)) {
        fprintf(stderr, "aidroid-broker: socket path too long\n");
        close(server);
        return 1;
    }
    if (bind(server, (struct sockaddr *)&address, sizeof(address)) != 0) {
        perror("aidroid-broker: bind");
        close(server);
        return 1;
    }
    if (chown(SOCKET_PATH, 0, app_uid) != 0 ||
        chmod(SOCKET_PATH, 0660) != 0) {
        perror("aidroid-broker: set socket permissions");
        close(server);
        unlink(SOCKET_PATH);
        return 1;
    }
    if (listen(server, 4) != 0) {
        perror("aidroid-broker: listen");
        close(server);
        unlink(SOCKET_PATH);
        return 1;
    }
    fprintf(stderr, "aidroid-broker: listening for uid %u at %s\n",
            (unsigned int)app_uid, SOCKET_PATH);

    for (;;) {
        int client = accept(server, NULL, NULL);
        if (client < 0) {
            if (errno == EINTR) {
                continue;
            }
            perror("aidroid-broker: accept");
            continue;
        }
        handle_client(client, app_uid);
        close(client);
    }
}
