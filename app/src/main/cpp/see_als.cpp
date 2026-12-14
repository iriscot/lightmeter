#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>

#if __has_include(<linux/qrtr.h>)
#include <linux/qrtr.h>
#else
// Linux QRTR UAPI types for NDK sysroots without linux/qrtr.h.
#include <stdint.h>
struct sockaddr_qrtr {
    sa_family_t sq_family;
    uint32_t sq_node;
    uint32_t sq_port;
};
constexpr uint32_t QRTR_PORT_CTRL = 0xfffffffeu;
constexpr uint32_t QRTR_TYPE_NEW_SERVER = 4;
constexpr uint32_t QRTR_TYPE_NEW_LOOKUP = 10;
#endif

#ifndef AF_QIPCRTR
#define AF_QIPCRTR 42
#endif

#include <algorithm>
#include <array>
#include <cerrno>
#include <chrono>
#include <cmath>
#include <cstdlib>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <optional>
#include <stdexcept>
#include <string>
#include <string_view>
#include <vector>

static_assert(sizeof(sockaddr_qrtr) == 12, "Unexpected Linux QRTR address ABI");
static_assert(sizeof(float) == 4, "SEE fixed32 requires 32-bit float");

using Bytes = std::string;
using View = std::string_view;
using Clock = std::chrono::steady_clock;

struct Suid {
    uint64_t low = 0, high = 0;
    bool operator==(const Suid& other) const {
        return low == other.low && high == other.high;
    }
};
constexpr Suid kLookup{0xababababababababULL, 0xababababababababULL};
constexpr uint32_t kSscService = 400;
constexpr uint32_t kAppsProcessor = 1;
constexpr uint32_t kWakeupDelivery = 0;
float report_rate = 100.0f;
View sensor_type = "ambient_light_back_strm";

uint64_t read_le(View bytes, size_t width) {
    if (bytes.size() < width) throw std::runtime_error("short fixed-width field");
    uint64_t value = 0;
    for (size_t i = 0; i < width; ++i)
        value |= uint64_t(uint8_t(bytes[i])) << (8 * i);
    return value;
}

void put_le(Bytes& out, uint64_t value, size_t width) {
    for (size_t i = 0; i < width; ++i) out.push_back(char((value >> (8 * i)) & 255));
}

uint64_t read_varint(View& bytes) {
    uint64_t value = 0;
    for (unsigned shift = 0; shift < 64 && !bytes.empty(); shift += 7) {
        uint8_t byte = uint8_t(bytes.front());
        bytes.remove_prefix(1);
        if (shift == 63 && byte > 1) break;
        value |= uint64_t(byte & 127) << shift;
        if (byte < 128) return value;
    }
    throw std::runtime_error("invalid varint");
}

void put_varint(Bytes& out, uint64_t value) {
    while (value >= 128) {
        out.push_back(char((value & 127) | 128));
        value >>= 7;
    }
    out.push_back(char(value));
}

struct Field {
    uint32_t tag;
    uint8_t wire;
    uint64_t number = 0;
    View bytes;
};

Field next_field(View& data) {
    uint64_t key = read_varint(data);
    if ((key >> 3) == 0 || (key >> 3) > 0x1fffffff)
        throw std::runtime_error("invalid protobuf tag");
    Field field{uint32_t(key >> 3), uint8_t(key & 7), 0, {}};
    uint64_t width = 0;
    switch (field.wire) {
        case 0: field.number = read_varint(data); return field;
        case 1: width = 8; break;
        case 2: width = read_varint(data); break;
        case 5: width = 4; break;
        default: throw std::runtime_error("unsupported protobuf wire type");
    }
    if (width > data.size()) throw std::runtime_error("truncated protobuf field");
    field.bytes = data.substr(0, width);
    data.remove_prefix(width);
    if (field.wire != 2) field.number = read_le(field.bytes, width);
    return field;
}

void put_field(Bytes& out, unsigned tag, unsigned wire, uint64_t value) {
    put_varint(out, (tag << 3) | wire);
    if (wire == 0) put_varint(out, value);
    else put_le(out, value, wire == 1 ? 8 : 4);
}

void put_message(Bytes& out, unsigned tag, View body) {
    put_varint(out, (tag << 3) | 2);
    put_varint(out, body.size());
    out.append(body);
}

Suid read_suid(View data) {
    Suid suid;
    unsigned seen = 0;
    while (!data.empty()) {
        auto f = next_field(data);
        if (f.wire != 1) continue;
        if (f.tag == 1) { suid.low = f.number; seen |= 1; }
        if (f.tag == 2) { suid.high = f.number; seen |= 2; }
    }
    if (seen != 3) throw std::runtime_error("missing SUID fields");
    return suid;
}

Bytes client_request(Suid suid, unsigned id, View payload) {
    Bytes uid, config, request, out;
    put_field(uid, 1, 1, suid.low);
    put_field(uid, 2, 1, suid.high);
    put_field(config, 1, 0, kAppsProcessor);
    put_field(config, 2, 0, kWakeupDelivery);
    put_message(request, 2, payload);
    put_field(request, 3, 0, 0);
    put_message(out, 1, uid);
    put_field(out, 2, 5, id);
    put_message(out, 3, config);
    put_message(out, 4, request);
    return out;
}

Bytes lookup_request() {
    Bytes payload;
    put_message(payload, 1, sensor_type);
    put_field(payload, 2, 0, 0);  // One lookup.
    put_field(payload, 3, 0, 0);  // Include non-default matches.
    return client_request(kLookup, 512, payload);
}

Bytes subscribe_request(Suid suid) {
    uint32_t bits;
    std::memcpy(&bits, &report_rate, sizeof(bits));
    Bytes payload;
    put_field(payload, 1, 5, bits);
    return sensor_type == "cct_back" ? client_request(suid, 514, {})
                                      : client_request(suid, 513, payload);
}

std::vector<Suid> lookup_result(View data) {
    View type;
    std::vector<Suid> suids;
    while (!data.empty()) {
        auto f = next_field(data);
        if (f.tag == 1 && f.wire == 2) type = f.bytes;
        if (f.tag == 2 && f.wire == 2) suids.push_back(read_suid(f.bytes));
    }
    return type == sensor_type ? suids : std::vector<Suid>{};
}

struct Event {
    uint32_t id = 0;
    uint64_t ticks = 0;
    View payload;
};

Event read_event(View data) {
    Event event;
    unsigned seen = 0;
    while (!data.empty()) {
        auto f = next_field(data);
        if (f.tag == 1 && f.wire == 5) { event.id = f.number; seen |= 1; }
        if (f.tag == 2 && f.wire == 1) { event.ticks = f.number; seen |= 2; }
        if (f.tag == 3 && f.wire == 2) { event.payload = f.bytes; seen |= 4; }
    }
    if (seen != 7) throw std::runtime_error("missing SEE event fields");
    return event;
}

struct Report {
    std::optional<Suid> source;
    std::vector<Event> events;
};

Report read_report(View data) {
    Report report;
    while (!data.empty()) {
        auto f = next_field(data);
        if (f.tag == 1 && f.wire == 2) report.source = read_suid(f.bytes);
        if (f.tag == 2 && f.wire == 2) report.events.push_back(read_event(f.bytes));
    }
    if (!report.source) throw std::runtime_error("missing SEE report SUID");
    return report;
}

float bits_to_float(uint32_t bits) {
    float number;
    std::memcpy(&number, &bits, sizeof(number));
    return number;
}

void read_floats(const Field& f, std::vector<float>& values) {
    if (f.wire == 5) {
        values.push_back(bits_to_float(f.number));
    } else if (f.wire == 2) {
        if (f.bytes.size() % 4) throw std::runtime_error("invalid packed float length");
        for (size_t i = 0; i < f.bytes.size(); i += 4)
            values.push_back(bits_to_float(read_le(f.bytes.substr(i), 4)));
    }
}

void print_event(const Event& event) {
    auto output = [&](unsigned tag, unsigned index, unsigned wire, auto value) {
        std::cout << sensor_type << ',' << event.id << ',' << event.ticks << ','
                  << tag << ',' << index << ',' << wire << ',' << value << '\n';
    };
    View data = event.payload;
    unsigned occurrence = 0;
    while (!data.empty()) {
        auto field = next_field(data);
        if (event.id == 1025 && field.tag == 1) {
            std::vector<float> values;
            read_floats(field, values);
            for (float value : values) output(1, occurrence++, 5, value);
        } else if (event.id == 768 && field.tag == 3 && field.wire == 2) {
            std::vector<float> values;
            read_floats(field, values);
            for (float value : values) output(3, occurrence++, 5, value);
        } else if (field.wire == 2) {
            Bytes hex;
            for (unsigned char byte : field.bytes) {
                hex.push_back("0123456789abcdef"[byte >> 4]);
                hex.push_back("0123456789abcdef"[byte & 15]);
            }
            output(field.tag, occurrence++, 2, hex);
        } else if (field.wire == 5 && (event.id == 882 || (event.id == 768 && field.tag <= 4))) {
            output(field.tag, occurrence++, 5, bits_to_float(field.number));
        } else {
            output(field.tag, occurrence++, field.wire, field.number);
        }
    }
}

struct Qmi {
    uint8_t flag;
    uint16_t txn, id;
    View tlvs;
};

Qmi read_qmi(View frame) {
    if (frame.size() < 7 || read_le(frame.substr(5), 2) != frame.size() - 7)
        throw std::runtime_error("invalid QMI frame length");
    return {uint8_t(frame[0]), uint16_t(read_le(frame.substr(1), 2)),
            uint16_t(read_le(frame.substr(3), 2)), frame.substr(7)};
}

std::optional<View> tlv(View data, uint8_t type) {
    while (!data.empty()) {
        if (data.size() < 3) throw std::runtime_error("short TLV header");
        auto length = read_le(data.substr(1), 2);
        if (length > data.size() - 3) throw std::runtime_error("short TLV body");
        if (uint8_t(data[0]) == type) return data.substr(3, length);
        data.remove_prefix(3 + length);
    }
    return std::nullopt;
}

Bytes qmi_request(uint16_t txn, View protobuf) {
    Bytes frame(1, '\0');
    put_le(frame, txn, 2);
    put_le(frame, 0x20, 2);
    put_le(frame, protobuf.size() + 9, 2);
    frame.push_back(1);
    put_le(frame, protobuf.size() + 2, 2);
    put_le(frame, protobuf.size(), 2);
    frame.append(protobuf);
    frame.append("\x10\x01\x00\x01", 4);  // Request jumbo indications.
    return frame;
}

Report indication(const Qmi& message) {
    auto field = tlv(message.tlvs, 2);
    if (!field || field->size() < 2 || read_le(*field, 2) != field->size() - 2)
        throw std::runtime_error("invalid QMI indication data array");
    return read_report(field->substr(2));
}

void check_reply(const Qmi& message) {
    auto field = tlv(message.tlvs, 2);
    if (!field || field->size() != 4) throw std::runtime_error("missing QMI result");
    if (read_le(*field, 2) != 0)
        throw std::runtime_error("QMI error " + std::to_string(read_le(field->substr(2), 2)));
    auto service = tlv(message.tlvs, 0x11);
    if (service && !service->empty()) {
        const auto result = read_le(*service, std::min<size_t>(service->size(), 4));
        if (result != 0) throw std::runtime_error("SEE result " + std::to_string(result));
    }
}

[[noreturn]] void os_error(const char* operation) {
    int error = errno;
    throw std::runtime_error(std::string(operation) + ": " + std::strerror(error));
}

struct Datagram {
    sockaddr_qrtr sender{};
    Bytes data;
};

class Socket {
    int fd_;
public:
    Socket() : fd_(socket(AF_QIPCRTR, SOCK_DGRAM | SOCK_CLOEXEC, 0)) {
        if (fd_ < 0) os_error("socket(AF_QIPCRTR)");
    }
    Socket(const Socket&) = delete;
    Socket& operator=(const Socket&) = delete;
    ~Socket() { close(fd_); }
    sockaddr_qrtr local() const {
        sockaddr_qrtr addr{};
        socklen_t len = sizeof(addr);
        if (getsockname(fd_, reinterpret_cast<sockaddr*>(&addr), &len) < 0)
            os_error("getsockname(QRTR)");
        return addr;
    }
    void send(const sockaddr_qrtr& addr, View data) const {
        if (sendto(fd_, data.data(), data.size(), 0,
                   reinterpret_cast<const sockaddr*>(&addr), sizeof(addr)) < 0)
            os_error("sendto(QRTR)");
    }
    std::optional<Datagram> receive(Clock::time_point deadline) const {
        while (Clock::now() < deadline) {
            auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                deadline - Clock::now()).count();
            pollfd ready{fd_, POLLIN, 0};
            int rc = poll(&ready, 1, int(std::max<int64_t>(1, ms)));
            if (rc < 0 && errno == EINTR) continue;
            if (rc < 0) os_error("poll(QRTR)");
            if (!rc) continue;
            std::array<char, 65536> bytes;
            Datagram packet;
            socklen_t len = sizeof(packet.sender);
            ssize_t n = recvfrom(fd_, bytes.data(), bytes.size(), MSG_TRUNC,
                                 reinterpret_cast<sockaddr*>(&packet.sender), &len);
            if (n < 0 && errno == EINTR) continue;
            if (n < 0) os_error("recvfrom(QRTR)");
            if (size_t(n) > bytes.size())
                throw std::runtime_error("truncated QRTR datagram");
            packet.data.assign(bytes.data(), size_t(n));
            return packet;
        }
        return std::nullopt;
    }
};

bool same_endpoint(const sockaddr_qrtr& a, const sockaddr_qrtr& b) {
    return a.sq_node == b.sq_node && a.sq_port == b.sq_port;
}

std::vector<sockaddr_qrtr> discover() {
    Socket sock;
    auto control = sock.local();
    control.sq_port = QRTR_PORT_CTRL;
    Bytes lookup;
    for (auto v : {uint32_t(QRTR_TYPE_NEW_LOOKUP), kSscService, 0u, 0u, 0u})
        put_le(lookup, v, 4);
    sock.send(control, lookup);
    std::vector<sockaddr_qrtr> endpoints;
    auto deadline = Clock::now() + std::chrono::seconds(3);
    while (auto datagram = sock.receive(deadline)) {
        View p = datagram->data;
        if (datagram->sender.sq_port != QRTR_PORT_CTRL || p.size() < 20 ||
            read_le(p, 4) != QRTR_TYPE_NEW_SERVER) continue;
        auto service = read_le(p.substr(4), 4);
        auto node = uint32_t(read_le(p.substr(12), 4));
        auto port = uint32_t(read_le(p.substr(16), 4));
        if (service == 0 && node == 0 && port == 0) {
            if (!endpoints.empty()) break;
            continue;
        }
        if (service == kSscService && port) {
            sockaddr_qrtr endpoint{AF_QIPCRTR, node, port};
            if (std::none_of(endpoints.begin(), endpoints.end(), [&](const auto& candidate) {
                    return same_endpoint(candidate, endpoint);
                })) endpoints.push_back(endpoint);
        }
    }
    return endpoints;
}

bool is_indication(const Qmi& message) {
    return message.flag == 4 && (message.id == 0x21 || message.id == 0x22);
}

bool capture(const sockaddr_qrtr& endpoint, unsigned seconds) {
    Socket sock;
    sock.send(endpoint, qmi_request(1, lookup_request()));
    auto lookup_deadline = Clock::now() + std::chrono::seconds(4);
    std::vector<Suid> found;
    while (auto packet = sock.receive(lookup_deadline)) {
        if (!same_endpoint(packet->sender, endpoint)) continue;
        auto qmi = read_qmi(packet->data);
        if (qmi.flag == 2 && qmi.id == 0x20 && qmi.txn == 1) check_reply(qmi);
        if (!is_indication(qmi)) continue;
        auto report = indication(qmi);
        if (!(*report.source == kLookup)) continue;
        for (auto event : report.events) {
            if (event.id != 768) continue;
            found = lookup_result(event.payload);
            if (!found.empty()) break;
        }
        if (!found.empty()) break;
    }
    if (found.empty()) return false;
    const View expected_bytes = sensor_type == "cct_back_strm" ? "bmsWCU3701ALS_Z1"
                              : sensor_type == "cct_back" ? "amsTCS3701H3U[Z1"
                                                         : "amsTCS3701ALS_Z1";
    const Suid expected{read_le(expected_bytes, 8), read_le(expected_bytes.substr(8), 8)};
    auto known = std::find(found.begin(), found.end(), expected);
    auto suid = known == found.end() ? found.front() : *known;
    std::cerr << "ALS SUID low=0x" << std::hex << suid.low
              << " high=0x" << suid.high << std::dec << " (" << found.size() << " matches)\n";

    sock.send(endpoint, qmi_request(2, subscribe_request(suid)));
    auto started = Clock::now();
    auto deadline = started + std::chrono::seconds(seconds);
    auto reply_deadline = started + std::chrono::seconds(4);
    bool acknowledged = false;
    unsigned raw = 0, frequency = 0;
    while (auto packet = sock.receive(acknowledged ? deadline : std::min(reply_deadline, deadline))) {
        if (!same_endpoint(packet->sender, endpoint)) continue;
        auto qmi = read_qmi(packet->data);
        if (qmi.flag == 2 && qmi.id == 0x20 && qmi.txn == 1) check_reply(qmi);
        if (qmi.flag == 2 && qmi.id == 0x20 && qmi.txn == 2) {
            check_reply(qmi);
            acknowledged = true;
        }
        if (!is_indication(qmi)) continue;
        auto report = indication(qmi);
        if (!(*report.source == suid)) continue;
        for (auto event : report.events) {
            print_event(event);
            raw += event.id == 882;
            frequency += event.id == 1025;
        }
        std::cout.flush();
    }
    std::cerr << "Capture totals: 882=" << raw << " 1025=" << frequency << '\n';
    if (!acknowledged && raw == 0 && frequency == 0)
        throw std::runtime_error("timed out waiting for the subscription response");
    return raw != 0 || frequency != 0;
}

void print_hex(View bytes) {
    for (unsigned char c : bytes)
        std::cout << std::hex << std::setw(2) << std::setfill('0') << unsigned(c);
    std::cout << std::dec << '\n';
}

Bytes from_hex(View text) {
    if (text.size() % 2) throw std::runtime_error("odd hex line length");
    auto nibble = [](char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        throw std::runtime_error("invalid hex digit");
    };
    Bytes out;
    out.reserve(text.size() / 2);
    for (size_t i = 0; i < text.size(); i += 2)
        out.push_back(char(nibble(text[i]) * 16 + nibble(text[i + 1])));
    return out;
}

void replay(const char* path) {
    std::ifstream in(path);
    if (!in) throw std::runtime_error("could not open replay file");
    for (std::string line; std::getline(in, line);) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        if (line.empty() || line[0] == '#') continue;
        auto frame = from_hex(line);
        auto qmi = read_qmi(frame);
        if (!is_indication(qmi)) throw std::runtime_error("expected a QMI indication");
        for (auto event : indication(qmi).events) print_event(event);
    }
    if (!in.eof()) throw std::runtime_error("could not read replay file");
}

uint32_t number(const char* argument, uint32_t max) {
    size_t end = 0;
    auto value = std::stoull(argument, &end, 0);
    if (end != std::strlen(argument) || value > max)
        throw std::runtime_error("invalid numeric argument");
    return uint32_t(value);
}

int main(int argc, char** argv) {
    try {
        if (const char* type = std::getenv("SEE_SENSOR")) sensor_type = type;
        if (sensor_type != "ambient_light_back_strm" && sensor_type != "cct_back_strm" && sensor_type != "cct_back")
            throw std::runtime_error("SEE_SENSOR must be ambient_light_back_strm, cct_back_strm, or cct_back");
        if (const char* rate = std::getenv("SEE_RATE")) {
            size_t end = 0;
            report_rate = std::stof(rate, &end);
            if (end != std::strlen(rate) || !std::isfinite(report_rate) || report_rate <= 0)
                throw std::runtime_error("invalid SEE_RATE");
        }
        std::cout << std::setprecision(9);
        const View mode = argc > 1 ? argv[1] : "--live";
        if (mode == "--requests" && argc == 2) {
            print_hex(lookup_request());
            const Bytes uid = sensor_type == "cct_back_strm" ? "bmsWCU3701ALS_Z1"
                            : sensor_type == "cct_back" ? "amsTCS3701H3U[Z1"
                                                       : "amsTCS3701ALS_Z1";
            print_hex(subscribe_request({read_le(uid, 8), read_le(View(uid).substr(8), 8)}));
            return 0;
        }
        if (mode == "--replay" && argc == 3) {
            replay(argv[2]);
            return 0;
        }
        std::vector<sockaddr_qrtr> endpoints;
        unsigned seconds = 10;
        if (mode == "--endpoint" && (argc == 4 || argc == 5)) {
            endpoints.push_back({AF_QIPCRTR, number(argv[2], UINT32_MAX),
                                           number(argv[3], UINT32_MAX)});
            if (argc == 5) seconds = number(argv[4], 3600);
        } else if ((mode == "--live" && argc <= 3) ||
                   (mode == "--discover" && argc == 2)) {
            if (argc == 3) seconds = number(argv[2], 3600);
            endpoints = discover();
            if (endpoints.empty()) throw std::runtime_error("QRTR service 400 was not discovered");
            for (auto address : endpoints)
                std::cerr << "SSC endpoint node=" << address.sq_node
                          << " port=" << address.sq_port << '\n';
            if (mode == "--discover") return 0;
        } else {
            throw std::runtime_error("usage: see_flicker [--live [SECONDS] | --discover | "
                                     "--endpoint NODE PORT [SECONDS] | --replay FILE | --requests]");
        }
        if (seconds == 0) throw std::runtime_error("duration must be at least one second");
        for (auto address : endpoints) {
            try {
                if (capture(address, seconds)) return 0;
                std::cerr << "No usable ALS stream at node=" << address.sq_node
                          << " port=" << address.sq_port << '\n';
            } catch (const std::exception& e) {
                std::cerr << "SSC endpoint " << address.sq_node << ':' << address.sq_port
                          << ": " << e.what() << '\n';
            }
        }
        return 1;
    } catch (const std::exception& e) {
        std::cerr << e.what() << '\n';
        return 1;
    }
}
