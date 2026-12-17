// XDroid360: BC textures re-encoded as ETC2/EAC on the CPU, for GPUs without BC (Mali, PowerVR; Xclipse for
// BC4/5). Without this they were decoded to RGBA8 (BC1 to A1R5G5B5), R8 or RG8: 2-8 times the memory and the
// sampling bandwidth of the console's data. ETC2/EAC is in every Vulkan driver of those GPUs and keeps the
// data block-compressed:
//   BC1, BC2, BC3 -> ETC2 RGBA8 (16 bytes a block; BC1's 8 become 16, so its 1-bit alpha is kept);
//   BC4 -> EAC R11 (8 bytes), BC5 -> EAC RG11 (16 bytes).
// Each block is decoded with nfsmw::bc::Bloque and encoded with etcpak (third_party/etcpak), the way
// StormDroid's and RimDroid's Vulkan wrappers do it.
#pragma once

#include <array>
#include <cstdint>
#include <span>
#include <vector>

#include "nfsmw_texturas_bc.h"

namespace nfsmw::etc2 {

// Bytes of an output block for a BC format (1-5).
inline uint32_t BytesBloqueSalida(bc::Formato formato) { return formato == bc::Formato::BC4 ? 8 : 16; }

// The same input as nfsmw::bc::Convertir: untiled, little-endian BC blocks, level after level, each level
// with all its layers, with no gaps. The output has the same order and shape (blocks), one ETC2/EAC block
// for each BC block, and the level offsets for the upload (offsets[n] = where level n starts). Large
// textures are shared out over the CPU's cores. Returns false, changing nothing, if the sizes don't add up.
bool Transcodificar(bc::Formato formato, std::span<const uint8_t> entrada, uint32_t ancho, uint32_t alto,
                    uint32_t capas, uint32_t niveles, std::vector<uint8_t>& salida,
                    std::array<uint32_t, 16>& offsets);

}  // namespace nfsmw::etc2
