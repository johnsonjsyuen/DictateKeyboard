"""Run with python3 -B app/src/main/cpp/opencl/test_lazy_opencl.py after fetching CrispASR."""

import os
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

from lazy_opencl import (
    REQUIRE_GROUP,
    TRACK_PROGRAM,
    generate,
    guard_conversions,
    handle_driver_errors,
)
from trim_opencl import harden_ggml_opencl_cpp


class LazyOpenClTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        root = Path(__file__).resolve().parents[5]
        source = Path(os.getenv("CRISPASR_SOURCE", root / "build/qwen-native/source"))
        upstream = source / "ggml/src/ggml-opencl"
        cls.original = harden_ggml_opencl_cpp((upstream / "ggml-opencl.cpp").read_text())
        cls.cvt = (upstream / "kernels/cvt.cl").read_text()
        generated, cls.guarded = generate(cls.original, cls.cvt)
        cls.cpp = handle_driver_errors(generated)

    def test_all_sources_retained_and_no_eager_loader(self):
        includes = r'#include "(.+?\.cl\.h)"'
        self.assertCountEqual(re.findall(includes, self.original), re.findall(includes, self.cpp))
        self.assertNotIn("load_cl_kernels(backend_ctx);", self.cpp)
        self.assertNotIn("exit(1);", self.cpp)
        self.assertNotIn("GGML_ABORT(", self.cpp)
        self.assertNotIn("CL_CHECK(clRelease", self.cpp)
        self.assertIn("cl_program_cache_try_load(", self.cpp)
        self.assertIn("cl_program_cache_try_save(", self.cpp)
        loader = self.cpp.split("static void load_cl_group(", 1)[1].split("static void require_cl_group(", 1)[0]
        self.assertEqual(loader.count("build_program_from_"), loader.count("track_program(build_program_from_"))

    def test_members_in_one_program_share_a_group(self):
        def groups(field):
            return set(re.findall(r"require_cl_group\(backend_ctx, (\d+)\), backend_ctx->" + field + r"\b", self.cpp))

        self.assertEqual(1, len(groups("kernel_add")))
        self.assertEqual(groups("kernel_add"), groups("kernel_add_row"))
        self.assertNotEqual(groups("kernel_add"), groups("kernel_mul"))
        self.assertEqual(groups("kernel_fwht"), groups("fwht_workgroup_size"))
        self.assertNotEqual(groups("kernel_convert_block_q4_K"), groups("kernel_convert_block_q5_K"))
        # Upstream already initializes this one dynamically in ensure_fa_pre_kernels.
        direct = re.findall(r"cl_kernel kernel = backend_ctx->(kernel_\w+)", self.cpp)
        self.assertEqual(["kernel_fa_v_transpose_q8"], direct)

    def test_new_initializer_needs_no_manifest(self):
        block = """
    {
        CL_CHECK((backend_ctx->kernel_example = clCreateKernel(prog, "example", &err), err));
    }
"""
        source = self.original.replace("    // add\n    {", block + "    // add\n    {", 1)
        generated, _ = generate(source + "\nuse(backend_ctx->kernel_example);", self.cvt)
        self.assertRegex(generated, r"use\(\(require_cl_group\(backend_ctx, \d+\), backend_ctx->kernel_example\)\);")

    def test_missing_or_duplicate_mapping_fails_build(self):
        with self.assertRaisesRegex(RuntimeError, "No OpenCL initializer"):
            generate(self.original + "\nuse(backend_ctx->kernel_unknown);", self.cvt)
        with self.assertRaisesRegex(RuntimeError, "multiply initialized"):
            generate(self.original.replace("backend_ctx->kernel_add_id =", "backend_ctx->kernel_add =", 1), self.cvt)

    def test_unmapped_nested_fields_and_new_receivers_fail_the_build(self):
        for field in ("backend_ctx->fa.kernel_unknown", "other->kernel_add", "c -> kernel_mul"):
            with self.subTest(field=field), self.assertRaises(RuntimeError):
                generate(self.original + f"\nuse({field});", self.cvt)

    def test_each_conversion_is_selected_independently(self):
        entries = re.findall(r"^kernel void (\w+)\(", self.cvt, re.MULTILINE)
        self.assertCountEqual(entries, re.findall(r"^#ifdef DICTATE_(\w+)$", self.guarded, re.MULTILINE))
        self.assertIn('compile_opts + " -DDICTATE_" + name', self.cpp)
        self.assertNotIn("clCreateKernel(backend_ctx->program_cvt", self.cpp)
        with self.assertRaisesRegex(RuntimeError, "entry points"):
            guard_conversions(self.cvt, set(entries[1:]))

    def test_upload_buffers_survive_failed_initialization(self):
        uploads = re.findall(
            r"^        cl_mem data_device = ggml_cl_create_temp_upload_buffer\(.*?^    \}",
            self.cpp,
            flags=re.MULTILINE | re.DOTALL,
        )
        self.assertGreaterEqual(len(uploads), 3)
        for block in uploads:
            self.assertIn("if (!data_device) throw ggml_cl_error", block)
            self.assertLess(block.index("upload_guard.buffer = data_device;"), block.index("require_cl_group("))
            self.assertIn("upload_guard.release();", block)
            self.assertNotIn("clReleaseMemObject(data_device)", block)
        for quant in ("q4_K", "q5_K", "q6_K"):
            self.assertRegex(
                self.cpp,
                rf"kernel = \([^\n]+\) \? .*kernel_convert_block_{quant}_noshuffle\) : "
                rf".*kernel_convert_block_{quant}\);",
            )

    def test_concurrent_first_access_and_failed_group(self):
        # Run the actual generated guard against a fake driver. No OpenCL or device needed.
        unload = self.cpp.split("if (ref_count == 0) {", 1)[1].split("prealloc_quant_trans.release();", 1)[0]
        code = (
            r"""
#include <cassert>
#include <mutex>
#include <thread>
struct ggml_backend_opencl_context {
    std::mutex group_mutex;
    signed char group_state[3] = {};
    bool program_cache_initialized = false;
    int program_cache = 0, device = 0, calls[3] = {};
    void unload() {"""
            + unload
            + r"""}
};
constexpr int CL_BUILD_PROGRAM_FAILURE = -11;
struct ggml_cl_error { ggml_cl_error(const char *, int) {} };
int cl_program_cache_init(int) { return 1; }
using cl_program = int;
void load_cl_group(ggml_backend_opencl_context * backend_ctx, unsigned group) {
"""
            + TRACK_PROGRAM
            + r"""
    assert(backend_ctx->program_cache == 1);
    ++backend_ctx->calls[group];
    if (group == 1 && backend_ctx->calls[group] == 1) throw ggml_cl_error("compiler failure", -11);
    track_program(42);
    if (group == 2) throw ggml_cl_error("kernel failed after obtaining a program", -11);
}
"""
            + REQUIRE_GROUP
            + r"""
int main() {
    ggml_backend_opencl_context first, second;
    std::thread users[8];
    for (auto & user : users) user = std::thread([&] { require_cl_group(&first, 0); });
    for (auto & user : users) user.join();
    assert(first.calls[0] == 1 && first.calls[1] == 0);
    for (int i = 0; i < 2; ++i) {
        try { require_cl_group(&first, 1); assert(false); } catch (const ggml_cl_error &) {}
    }
    assert(first.calls[1] == 1);
    try { require_cl_group(&first, 2); assert(false); } catch (const ggml_cl_error &) {}
    first.unload();
    try { require_cl_group(&first, 2); assert(false); } catch (const ggml_cl_error &) {}
    assert(first.calls[2] == 1);  // Never overwrite partial handles in this process.
    require_cl_group(&first, 0);
    require_cl_group(&first, 1);
    assert(first.calls[0] == 1 && first.calls[1] == 2);
    require_cl_group(&second, 0);
    assert(second.calls[0] == 1);
}
"""
        )
        with tempfile.TemporaryDirectory() as tmp:
            exe = Path(tmp) / "test"
            subprocess.run(
                [os.getenv("CXX", "c++"), "-std=c++17", "-pthread", "-x", "c++", "-", "-o", exe],
                input=code,
                text=True,
                check=True,
            )
            subprocess.run([exe], check=True, timeout=10)


if __name__ == "__main__":
    unittest.main()
