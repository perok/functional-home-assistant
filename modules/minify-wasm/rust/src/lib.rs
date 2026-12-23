//! The add-on's CSS and JS minifier. `build.sh` builds it to `minify.wasm`, sbt
//! turns that into JVM classes, and `fh.view.build.Minifier` calls it.
//!
//! The caller writes UTF-8 into memory from `alloc` and passes it to `css` or
//! `js`, which take it over. The answer is `pointer << 32 | length`: a byte, 0
//! for a result and 1 for an error, then the text. Answers are never freed: an
//! instance lives for one batch.

use lightningcss::printer::PrinterOptions;
use lightningcss::stylesheet::{ParserOptions, StyleSheet};
use lightningcss::targets::{Features, Targets};
use oxc_allocator::Allocator;
use oxc_codegen::{Codegen, CodegenOptions};
use oxc_compat::EngineTargets;
use oxc_minifier::{CompressOptions, MangleOptions, Minifier, MinifierOptions};
use oxc_parser::{ParseOptions, Parser};
use oxc_span::SourceType;

#[unsafe(no_mangle)]
pub extern "C" fn alloc(length: u32) -> *mut u8 {
    Box::into_raw(vec![0u8; length as usize].into_boxed_slice()).cast()
}

/// # Safety
/// `at` came from `alloc(length)` and is passed once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn css(at: *mut u8, length: u32) -> u64 {
    answer(minify_css(&unsafe { taken(at, length) }))
}

/// # Safety
/// As [`css`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn js(at: *mut u8, length: u32) -> u64 {
    answer(minify_js(&unsafe { taken(at, length) }))
}

unsafe fn taken(at: *mut u8, length: u32) -> String {
    let bytes = unsafe { Vec::from_raw_parts(at, length as usize, length as usize) };
    String::from_utf8_lossy(&bytes).into_owned()
}

fn answer(result: Result<String, String>) -> u64 {
    let (tag, text) = match result {
        Ok(text) => (0, text),
        Err(text) => (1, text),
    };
    let mut bytes = vec![tag];
    bytes.extend_from_slice(text.as_bytes());
    let bytes = bytes.leak();
    ((bytes.as_ptr() as u64) << 32) | bytes.len() as u64
}

fn minify_css(source: &str) -> Result<String, String> {
    let sheet = StyleSheet::parse(source, ParserOptions::default()).map_err(|e| {
        // lightningcss counts lines from 0.
        let at = e.loc.as_ref();
        let at = at.map(|l| format!(" (line {}, col {})", l.line + 1, l.column));
        format!("{}{}", e.kind, at.unwrap_or_default())
    })?;
    let options = PrinterOptions {
        minify: true,
        // Otherwise `min-width` is shortened to `width>=`, which Safari before
        // 16.4 drops, the whole block with it.
        targets: Targets {
            include: Features::MediaRangeSyntax,
            ..Targets::default()
        },
        ..PrinterOptions::default()
    };
    sheet
        .to_css(options)
        .map(|css| css.code)
        .map_err(|e| e.to_string())
}

/// `source` is a function's body: it may `return`, and its top-level names are
/// nobody else's. CommonJS is the source type that means that.
fn minify_js(source: &str) -> Result<String, String> {
    let allocator = Allocator::default();
    let parsed = Parser::new(&allocator, source, SourceType::cjs())
        .with_options(ParseOptions {
            allow_return_outside_function: true,
            ..ParseOptions::default()
        })
        .parse();
    if let Some(e) = parsed.diagnostics.first() {
        let at = e.labels.first().map(|l| position(source, l.offset() as usize));
        return Err(format!("{e}{}", at.unwrap_or_default()));
    }
    let mut program = parsed.program;
    let minified = Minifier::new(MinifierOptions {
        mangle: Some(MangleOptions::default()),
        compress: Some(CompressOptions {
            // The newest syntax it may INTRODUCE; the author's own is kept.
            target: EngineTargets::from_target("es2019").map_err(|e| e.to_string())?,
            ..CompressOptions::smallest()
        }),
        ..MinifierOptions::default()
    })
    .minify(&allocator, &mut program);
    Ok(Codegen::new()
        .with_options(CodegenOptions::minify())
        .with_scoping(minified.scoping)
        .build(&program)
        .code)
}

fn position(source: &str, offset: usize) -> String {
    let before = source.get(..offset).unwrap_or(source);
    let line = before.matches('\n').count() + 1;
    let column = before.rsplit('\n').next().unwrap_or("").chars().count() + 1;
    format!(" (line {line}, col {column})")
}
