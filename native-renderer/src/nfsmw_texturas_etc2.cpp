// XDroid360: BC -> ETC2/EAC re-encoding (see nfsmw_texturas_etc2.h).
//
// etcpak takes pixels as 32-bit words with blue in the low byte, then green, red and alpha (its own image
// loader reads them so); its EAC encoders take their channels from the red byte (R11) and from the red and
// green bytes (RG11). One 4x4 block is 16 words, row after row, passed with width 4.
#include "nfsmw_texturas_etc2.h"

#include <algorithm>
#include <atomic>
#include <limits>
#include <thread>

#include "../third_party/etcpak/ProcessRGB.hpp"

namespace nfsmw::etc2 {
namespace {

void Recodificar(bc::Formato formato, const uint8_t* bloque, uint8_t* salida) {
  uint8_t pixeles[64];
  bc::Bloque(formato, bloque, pixeles);
  uint32_t px[16];
  auto* destino = reinterpret_cast<uint64_t*>(salida);
  if (formato == bc::Formato::BC4) {
    for (int i = 0; i < 16; ++i) px[i] = uint32_t(pixeles[i]) << 16;
    CompressEacR(px, destino, 1, 4);
    return;
  }
  if (formato == bc::Formato::BC5) {
    for (int i = 0; i < 16; ++i) px[i] = uint32_t(pixeles[2 * i]) << 16 | uint32_t(pixeles[2 * i + 1]) << 8;
    CompressEacRg(px, destino, 1, 4);
    return;
  }
  for (int i = 0; i < 16; ++i) {
    const uint8_t* p = pixeles + 4 * i;
    px[i] = uint32_t(p[2]) | uint32_t(p[1]) << 8 | uint32_t(p[0]) << 16 | uint32_t(p[3]) << 24;
  }
  CompressEtc2Rgba(px, destino, 1, 4, true);
}

// A run of blocks: the unit of work the threads share.
struct Tramo {
  const uint8_t* entrada;
  uint8_t* salida;
  uint32_t bloques;
};

}  // namespace

bool Transcodificar(bc::Formato formato, std::span<const uint8_t> entrada, uint32_t ancho, uint32_t alto,
                    uint32_t capas, uint32_t niveles, std::vector<uint8_t>& salida,
                    std::array<uint32_t, 16>& offsets) {
  if (uint8_t(formato) < 1 || uint8_t(formato) > 5 || !ancho || !alto || !capas || !niveles ||
      niveles > offsets.size()) {
    return false;
  }
  const uint32_t bytes_in = bc::BytesBloque(formato);
  const uint32_t bytes_out = BytesBloqueSalida(formato);
  constexpr uint64_t kLimite = std::numeric_limits<uint32_t>::max();
  uint64_t total_in = 0;
  uint64_t total_out = 0;
  std::array<uint32_t, 16> nuevos{};
  for (uint32_t n = 0; n < niveles; ++n) {
    const uint64_t bloques =
        uint64_t((std::max(ancho >> n, 1u) + 3) / 4) * ((std::max(alto >> n, 1u) + 3) / 4) * capas;
    if (total_out > kLimite || bloques * bytes_out > kLimite - total_out) {
      return false;
    }
    nuevos[n] = uint32_t(total_out);  // a multiple of 8 or 16: aligned for VkBufferImageCopy
    total_in += bloques * bytes_in;
    total_out += bloques * bytes_out;
  }
  if (total_in != entrada.size()) {
    return false;
  }
  salida.resize(size_t(total_out));
  // Runs of up to 256 blocks: small enough to balance the threads, large enough to cost nothing to hand out.
  constexpr uint32_t kBloquesTramo = 256;
  const uint64_t total_bloques = total_in / bytes_in;
  std::vector<Tramo> tramos;
  tramos.reserve(size_t((total_bloques + kBloquesTramo - 1) / kBloquesTramo));
  for (uint64_t b = 0; b < total_bloques; b += kBloquesTramo) {
    tramos.push_back({entrada.data() + b * bytes_in, salida.data() + b * bytes_out,
                      uint32_t(std::min<uint64_t>(kBloquesTramo, total_bloques - b))});
  }
  std::atomic<size_t> siguiente{0};
  const auto trabajar = [&] {
    for (size_t i; (i = siguiente.fetch_add(1, std::memory_order_relaxed)) < tramos.size();) {
      const Tramo& t = tramos[i];
      for (uint32_t k = 0; k < t.bloques; ++k) {
        Recodificar(formato, t.entrada + size_t(k) * bytes_in, t.salida + size_t(k) * bytes_out);
      }
    }
  };
  // A few small textures on the calling thread; from 256x256 up (4,096 blocks) over up to 8 cores.
  const uint32_t hilos =
      total_bloques < 4096 ? 1 : std::clamp(std::thread::hardware_concurrency(), 1u, 8u);
  std::vector<std::thread> ayudantes;
  for (uint32_t h = 1; h < hilos; ++h) {
    ayudantes.emplace_back(trabajar);
  }
  trabajar();
  for (std::thread& h : ayudantes) {
    h.join();
  }
  offsets = nuevos;
  return true;
}

}  // namespace nfsmw::etc2
