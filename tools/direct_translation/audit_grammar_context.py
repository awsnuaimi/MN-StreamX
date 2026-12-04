"""Controlled gender/number/person/context probes for the pinned PL-AR model.
References are illustrative, not exact-match grammar or semantic correctness tests.
"""
import argparse
import json
from pathlib import Path

from audit_caption_integrity import execute
from publish_model import verify_folder

CASES = [
  [
    "mother_future",
    "Moja mama znajdzie salę.",
    "ستجد أمي القاعة."
  ],
  [
    "father_future",
    "Mój tata znajdzie salę.",
    "سيجد أبي القاعة."
  ],
  [
    "mother_ready",
    "Moja mama jest gotowa.",
    "أمي جاهزة."
  ],
  [
    "father_ready",
    "Mój tata jest gotowy.",
    "أبي جاهز."
  ],
  [
    "mother_tired",
    "Moja mama była zmęczona.",
    "كانت أمي متعبة."
  ],
  [
    "father_tired",
    "Mój tata był zmęczony.",
    "كان أبي متعبًا."
  ],
  [
    "mother_past",
    "Moja mama znalazła salę.",
    "وجدت أمي القاعة."
  ],
  [
    "father_past",
    "Mój tata znalazł salę.",
    "وجد أبي القاعة."
  ],
  [
    "sister_future",
    "Moja siostra wróci jutro.",
    "ستعود أختي غدًا."
  ],
  [
    "brother_future",
    "Mój brat wróci jutro.",
    "سيعود أخي غدًا."
  ],
  [
    "she_past",
    "Ona znalazła klucz.",
    "وجدت هي المفتاح."
  ],
  [
    "he_past",
    "On znalazł klucz.",
    "وجد هو المفتاح."
  ],
  [
    "girl_past",
    "Dziewczynka znalazła klucz.",
    "وجدت الفتاة المفتاح."
  ],
  [
    "boy_past",
    "Chłopiec znalazł klucz.",
    "وجد الفتى المفتاح."
  ],
  [
    "female_teacher",
    "Nauczycielka jest gotowa.",
    "المعلمة جاهزة."
  ],
  [
    "male_teacher",
    "Nauczyciel jest gotowy.",
    "المعلم جاهز."
  ],
  [
    "female_self",
    "Jestem gotowa.",
    "أنا جاهزة."
  ],
  [
    "male_self",
    "Jestem gotowy.",
    "أنا جاهز."
  ],
  [
    "mother_occupation",
    "Moja mama jest nauczycielką.",
    "أمي معلمة."
  ],
  [
    "father_occupation",
    "Mój tata jest nauczycielem.",
    "أبي معلم."
  ],
  [
    "subject_missing",
    "Znajdzie salę.",
    "سيجد أو ستجد؛ الجنس غير محدد دون سياق."
  ],
  [
    "mother_context",
    "Jutro po śniadaniu w naszym nowym dużym budynku szkolnym moja kochana mama znajdzie salę.",
    "ستجد أمي العزيزة القاعة غدًا بعد الفطور في مبنى مدرستنا الجديد الكبير."
  ],
  [
    "father_context",
    "Jutro po śniadaniu w naszym nowym dużym budynku szkolnym mój kochany tata znajdzie salę.",
    "سيجد أبي العزيز القاعة غدًا بعد الفطور في مبنى مدرستنا الجديد الكبير."
  ],
  [
    "mother_future_asr_style",
    "moja mama znajdzie salę",
    "ستجد أمي القاعة."
  ],
  [
    "mother_context_asr_style",
    "jutro po śniadaniu w naszym nowym dużym budynku szkolnym moja kochana mama znajdzie salę",
    "ستجد أمي العزيزة القاعة غدًا بعد الفطور في مبنى مدرستنا الجديد الكبير."
  ],
  [
    "father_context_asr_style",
    "jutro po śniadaniu w naszym nowym dużym budynku szkolnym mój kochany tata znajdzie salę",
    "سيجد أبي العزيز القاعة غدًا بعد الفطور في مبنى مدرستنا الجديد الكبير."
  ],
  [
    "girls_plural",
    "Dziewczynki są zmęczone.",
    "الفتيات متعبات."
  ],
  [
    "boys_plural",
    "Chłopcy są zmęczeni.",
    "الأولاد متعبون."
  ],
  [
    "two_girls",
    "Dwie dziewczynki są gotowe.",
    "الفتاتان جاهزتان."
  ],
  [
    "two_boys",
    "Dwaj chłopcy są gotowi.",
    "الولدان جاهزان."
  ],
  [
    "women_first_plural",
    "My jesteśmy gotowe.",
    "نحن جاهزات."
  ],
  [
    "men_first_plural",
    "My jesteśmy gotowi.",
    "نحن جاهزون."
  ],
  [
    "women_past_plural",
    "One wróciły wczoraj.",
    "هن عدن أمس."
  ],
  [
    "men_past_plural",
    "Oni wrócili wczoraj.",
    "هم عادوا أمس."
  ],
  [
    "first_plural_future",
    "My pójdziemy jutro do szkoły.",
    "سنذهب غدًا إلى المدرسة."
  ],
  [
    "third_plural_future",
    "Oni pójdą jutro do szkoły.",
    "سيذهبون غدًا إلى المدرسة."
  ],
  [
    "women_explicit_ready",
    "My kobiety jesteśmy gotowe.",
    "نحن النساء مستعدات."
  ],
  [
    "girls_explicit_ready",
    "My dziewczyny jesteśmy gotowe.",
    "نحن الفتيات مستعدات."
  ],
  [
    "sisters_ready",
    "Moje siostry są gotowe.",
    "أخواتي مستعدات."
  ],
  [
    "brothers_ready",
    "Moi bracia są gotowi.",
    "إخوتي مستعدون."
  ],
  [
    "sisters_occupation",
    "Moje siostry są nauczycielkami.",
    "أخواتي معلمات."
  ],
  [
    "brothers_occupation",
    "Moi bracia są nauczycielami.",
    "إخوتي معلمون."
  ],
  [
    "women_explicit_future",
    "Te kobiety znajdą salę.",
    "ستجد هؤلاء النساء القاعة."
  ],
  [
    "men_explicit_future",
    "Ci mężczyźni znajdą salę.",
    "سيجد هؤلاء الرجال القاعة."
  ]
]


def legacy_chunks(text):
    """The uploaded 12-word/100-character live policy, for counterfactual comparison."""
    parts, words = [], []
    chars = 0
    def flush():
        nonlocal chars
        if words:
            parts.append(' '.join(words))
        words.clear()
        chars = 0
    for line in text.splitlines():
        for word in line.split():
            if len(words) >= 12 or chars + 1 + len(word) > 100:
                flush()
            chars += len(word) + (1 if words else 0)
            words.append(word)
            if word[-1] in '.?!;…':
                flush()
        flush()
    return parts


def run(model, report):
    import sentencepiece as spm
    verify_folder(model)
    source = spm.SentencePieceProcessor(model_file=str(model / 'source.spm'))
    result = execute(model, [text for _, text, _ in CASES], 1)
    controls = []
    for (name, text, reference), sample in zip(CASES, result['samples']):
        controls.append({'id':name, 'polish':text,
                         'illustrative_arabic_reference':reference,
                         'arabic':sample['output'], 'status':sample['status'],
                         'source_tokens_including_prefix_eos':len(source.encode(text, out_type=str)) + 2})
    probes = [row for row in CASES if '_context' in row[0]]
    all_parts = [part for _, text, _ in probes for part in legacy_chunks(text)]
    separated = execute(model, all_parts, 1)
    offset = 0
    comparisons = []
    for name, text, _ in probes:
        parts = legacy_chunks(text)
        samples = separated['samples'][offset:offset + len(parts)]
        offset += len(parts)
        comparisons.append({'id':name, 'source':text, 'legacy_chunks':parts,
                            'legacy_outputs':[r['output'] for r in samples],
                            'legacy_joined_output':' '.join(r['output'] for r in samples),
                            'whole_context_output':next(r['arabic'] for r in controls if r['id'] == name)})
    value = {'schema':1, 'kind':'grammar-context-text-audit',
             'revision':'0284a0a28fef5f4a87984e1887a6fd64cdb58604',
             'cases':controls, 'context_comparisons':comparisons,
             'automatic_grammar_accuracy_score':None,
             'limits':['Controlled written input, not a reconstruction of user audio.',
                       'Arabic word order and unvocalized forms can be ambiguous; manual review is required.',
                       'References are examples, not mandatory output strings.',
                       'This audit does not isolate original-weight quality from quantization or search.',
                       'No model weights or Arabic output strings are patched.',
                       'TV throughput and audio accuracy are not measured.']}
    report.write_text(json.dumps(value,ensure_ascii=False,indent=2) + '\n')
    for row in controls:
        print(json.dumps({'id':row['id'], 'arabic':row['arabic'], 'status':row['status']},ensure_ascii=False),flush=True)
    for row in comparisons:
        print(json.dumps(row,ensure_ascii=False),flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--model',type=Path,required=True)
    parser.add_argument('--report',type=Path,required=True)
    args = parser.parse_args()
    run(args.model,args.report)