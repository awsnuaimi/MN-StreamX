# Patch the verified Marian snapshot, including already configured build trees.
function(mnx_patch_quantized_tensors root)
    set(cpu "${root}/src/tensors/cpu")
    configure_file("${CMAKE_CURRENT_FUNCTION_LIST_DIR}/BergamotQuantized.h"
        "${cpu}/mnx_quantized.h" COPYONLY)
    foreach(header IN ITEMS integer_common ruy_interface intgemm_interface)
        set(path "${cpu}/${header}.h")
        file(READ "${path}" source)
        if(source MATCHES "MNX_PACKED_QUANT_V1")
            continue()
        endif()

        if(header STREQUAL "integer_common")
            set(original "5148b27983bb76c6e64382bb7e6c890d05cb947184d266a6bec533ca3ab2fb1d")
            string(REPLACE
                "*(reinterpret_cast<const float *>(reinterpret_cast<const Integer *>(input) + item.shape.elements()))"
                "mnx::quantMultiplier<Integer>(input, item.shape.elements())" source "${source}")
            string(REPLACE
                "*(reinterpret_cast<float *>(&(*(output_tensor + item.shape.elements())))) = quantMult"
                "mnx::storeQuantMultiplier<Integer>(item.bytes->data(), item.shape.elements(), quantMult)" source "${source}")
            string(REPLACE
                "reinterpret_cast<const Integer *>(input)[i]*(1/quantMult)"
                "mnx::loadPacked<Integer>(input, i * sizeof(Integer)) * (1/quantMult)" source "${source}")
            string(REPLACE
                "std::memcpy(output_tensor, reinterpret_cast<const Integer *>(input),"
                "std::memcpy(output_tensor, input," source "${source}")
            string(REPLACE "#pragma once" "#pragma once\n#include \"mnx_quantized.h\"" source "${source}")
        else()
            if(header STREQUAL "ruy_interface")
                set(original "5475161735e443a155189bd89efd4123309de07c021f1709a1eae3ae0ed9f3d8")
                set(integer "int8_t")
            else()
                set(original "8a00a68b5464449c3122f23f04f633991a83aefd83e1c0e3c3aaf087213f2be3")
                set(integer "Integer")
            endif()
            foreach(index IN ITEMS 0 1)
                set(tensor "child(${index})->val()")
                string(REPLACE
                    "*(reinterpret_cast<float *>(reinterpret_cast<${integer} *>(${tensor}->data()) + ${tensor}->shape().elements()))"
                    "mnx::quantMultiplier<${integer}>(${tensor}->data(), ${tensor}->shape().elements())" source "${source}")
            endforeach()
        endif()
        file(SHA256 "${path}" actual)
        if(NOT actual STREQUAL original)
            message(FATAL_ERROR "Pinned Marian ${header}.h changed; review the quantization scale accesses")
        endif()
        file(WRITE "${path}" "// MNX_PACKED_QUANT_V1\n${source}")
    endforeach()
endfunction()