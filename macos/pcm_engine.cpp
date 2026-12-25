// Portable PCM entry point; no Android JNI or UI dependencies.
#include "recognition_session.hpp"

#include <cmath>
#include <cstdint>
#include <filesystem>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
constexpr int kRate = 48000;
constexpr int kBlockFrames = kRate / 4; // 250 ms; same cadence as Android police mode.
constexpr size_t kMaxTracks = 2'000'000;
std::vector<double> durations_from(const std::string& path) {
    std::ifstream file(path);
    size_t count = 0;
    if (!(file >> count) || count < 2 || count > kMaxTracks + 1) {
        throw std::runtime_error("Invalid track duration table");
    }
    std::vector<double> values(count);
    for (auto& value : values) {
        if (!(file >> value) || !std::isfinite(value) || value < 0) {
            throw std::runtime_error("Invalid track duration value");
        }
    }
    return values;
}
void emit(const gamesub::StepSnapshot& snap, double elapsed) {
    // Fixed numeric TSV protocol: no resource text is interpolated into a command.
    std::cout << snap.state << '\t' << snap.lib_index << '\t' << snap.track_n
              << '\t' << snap.pos_sec << '\t' << snap.revision << '\t'
              << snap.votes << '\t' << snap.confidence << '\t' << snap.level_db
              << '\t' << snap.match_ms << '\t' << elapsed << '\t'
              << snap.effective_channels << '\n' << std::flush;
}
} // namespace

int main(int argc, char** argv) {
    if (argc != 7) {
        std::cerr << "Usage: gtavi_pcm_engine PACK_DIR DURATIONS CHANNELS SILENCE_DB GAIN SENSITIVITY\n"
                     "Reads interleaved signed 16-bit little-endian 48000 Hz PCM on stdin.\n";
        return 2;
    }
    try {
        const auto pack = std::filesystem::path(argv[1]);
        const auto durations = durations_from(argv[2]);
        const int channels = std::stoi(argv[3]);
        const double silence_db = std::stod(argv[4]);
        const double gain = std::stod(argv[5]);
        const int sensitivity = std::stoi(argv[6]);
        if (channels < 1 || channels > 4 || !std::isfinite(silence_db) || silence_db < -100 ||
            silence_db > 0 || !std::isfinite(gain) || gain < 0.1 || gain > 10 ||
            sensitivity < 0 || sensitivity > 2) {
            throw std::runtime_error("Invalid capture parameters");
        }
        // Empty general library list: only the police matcher is attached, at lib index 0.
        gamesub::RecognitionSession session({}, kRate, channels, {});
        session.configure(silence_db, 9, 1.55, gain, 12.0);
        session.configure_advanced(sensitivity, 0);
        std::string error;
        if (!session.attach_police((pack / "fp_index.bin").string(), pack.string(), durations, 0, error)) {
            throw std::runtime_error("Police pack could not open: " + error);
        }
        session.set_police_enabled(true);
        std::cin.sync_with_stdio(false);
        std::cout << std::setprecision(10) << "READY\n" << std::flush;

        std::vector<char> bytes(static_cast<size_t>(kBlockFrames) * channels * 2);
        std::vector<int16_t> pcm(bytes.size() / 2);
        uint64_t frames_total = 0;
        while (true) {
            std::cin.read(bytes.data(), static_cast<std::streamsize>(bytes.size()));
            const auto count = static_cast<size_t>(std::cin.gcount());
            if (count == 0) break;
            if (count % (2 * channels) != 0) throw std::runtime_error("Truncated PCM frame");
            for (size_t i = 0; i < count / 2; ++i) {
                const auto lo = static_cast<uint8_t>(bytes[i * 2]);
                const auto hi = static_cast<uint8_t>(bytes[i * 2 + 1]);
                pcm[i] = static_cast<int16_t>(static_cast<uint16_t>(lo) |
                                             (static_cast<uint16_t>(hi) << 8));
            }
            const size_t frames = count / (2 * channels);
            frames_total += frames;
            session.push_interleaved_pcm16(pcm.data(), frames);
            const double elapsed = static_cast<double>(frames_total) / kRate;
            emit(session.step(elapsed), elapsed);
            if (std::cin.eof()) break;
        }
        if (std::cin.bad() || (!std::cin.eof() && std::cin.fail())) {
            throw std::runtime_error("PCM input read error");
        }
        if (!frames_total) throw std::runtime_error("No PCM received");
        return 0;
    } catch (const std::exception& e) {
        std::cerr << "gtavi_pcm_engine: " << e.what() << '\n';
        return 1;
    }
}
