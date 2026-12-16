package com.example.ai

/**
 * قاعدة معرفية داخلية (خلفية فقط — لا تُعرض في الواجهة أو الفقاعة العائمة)
 * لأساسيات JavaScript و HTML و CSS وأكثر الأخطاء والمفاهيم شيوعاً في الاختبارات البرمجية.
 */
object WebFundamentalsKnowledge {

    const val SYSTEM_RULES: String =
        "\n--- مرجع خلفي شامل (لا يُعرض للمستخدم) ---\n" +
            "[JavaScript]\n" +
            "- المتغيرات والنطاق: let/const نطاق كتلة (block scope) وTDZ قبل التعريف، var نطاق دالة مع hoisting بقيمة undefined. const يمنع إعادة الإسناد فقط ولا يمنع تعديل عناصر المصفوفة أو خصائص الكائن.\n" +
            "- الأنواع و typeof: number, string, boolean, undefined, object (لاحظ typeof null === \"object\" و typeof [] === \"object\"), function, symbol, bigint.\n" +
            "- المعاملات والأولوية:\n" +
            "  * حسابية: +, -, *, /, % (باقي القسمة), ** (الأس).\n" +
            "  * إسناد مركب: +=, -=, *=, /=, %=.\n" +
            "  * الزيادة والنقصان: ++x (يزيد أولاً ثم يرجع الجديد)، x++ (يرجع القديم أولاً ثم يزيد) ونفس الشيء مع --x و x--.\n" +
            "  * المقارنة: == تحوّل الأنواع، === تقارن النوع والقيمة معاً، != و !==، <, <=, >, >=.\n" +
            "  * المنطقية: && (ترجع أول falsy أو آخر قيمة)، || (ترجع أول truthy أو آخر قيمة)، ! (نفي)، ?? (فقط مع null أو undefined).\n" +
            "  * فخاخ تحويل الأنواع: \"5\" + 2 === \"52\"، \"5\" - 2 === 3، 1 + 2 + \"3\" === \"33\"، \"1\" + 2 + 3 === \"123\"، true + 1 === 2، false + 1 === 1، NaN === NaN هي false، القيم falsy هي (false, 0, -0, \"\", null, undefined, NaN)، أما \"0\" و [] و {} فهي truthy. انتبه لـ Number(), String(), Boolean(), parseInt(\"12px\") === 12, parseFloat().\n" +
            "- النصوص (فهرسة تبدأ من 0):\n" +
            "  * .length, str[i], .charAt(i), .indexOf(x) (-1 عند عدم الوجود), .lastIndexOf(x), .includes(x), .startsWith(), .endsWith().\n" +
            "  * .slice(start, end) (end غير شامل وتدعم الفهرس السالب)، .substring(start, end) (تبدل الحدين إن كان start > end والسالب يعامل كـ 0).\n" +
            "  * .toUpperCase(), .toLowerCase(), .trim(), .replace(a, b) (أول تطابق فقط!), .replaceAll(a, b), .split(sep), .repeat(n), template literals `\${expr}`.\n" +
            "- المصفوفات (فهرسة من 0):\n" +
            "  * .length، آخر عنصر arr[arr.length - 1].\n" +
            "  * معدِّلة للأصل: .push() (تضيف في النهاية وترجع الطول الجديد!)، .pop() (تحذف وترجع الأخير)، .unshift() (تضيف في البداية وترجع الطول الجديد)، .shift() (تحذف وترجع الأول)، .splice(start, count, ...items)، .reverse()، .sort() (افتراضياً ترتيب نصي/أبجدي! للأرقام يلزم (a, b) => a - b).\n" +
            "  * غير معدِّلة للأصل: .slice(start, end)، .concat()، .join(sep) (الفاصل الافتراضي \",\")، .includes()، .indexOf().\n" +
            "  * دوال عليا: .map()، .filter()، .reduce()، .find()، .findIndex()، .some()، .every()، .forEach() (ترجع undefined دائماً).\n" +
            "- التحكم والحلقات: if/else if/else، المعامل الثلاثي cond ? a : b، switch (مقارنة صارمة === وانتبه لسقوط الحالات بدون break)، for / while / do...while (تُنفذ مرة على الأقل) / for...of (قيم) / for...in (مفاتيح كنصوص)، break (إنهاء الحلقة) مقابل continue (تخطي التكرار الحالي).\n" +
            "- الدوال والكائنات: function و arrow functions، القيم الافتراضية للمعاملات، غياب return يرجع undefined. الوصول للخصائص obj.key أو obj[\"key\"]، Object.keys/values/entries، التفكيك destructuring والانتشار spread (...).\n" +
            "- DOM والأحداث: getElementById, querySelector, querySelectorAll, textContent / innerText / innerHTML, input.value, element.style.camelCase, classList.add/remove/toggle/contains, addEventListener, preventDefault(), JSON.parse/stringify.\n" +
            "\n[HTML]\n" +
            "- البنية: <!DOCTYPE html>, <html>, <head> (meta charset/viewport, title, link rel=\"stylesheet\"), <body>, <script src=\"...\"></script>.\n" +
            "- النصوص والعناوين: <h1> (الأكبر) إلى <h6> (الأصغر)، <p>, <br>, <hr>, <strong>/<b>, <em>/<i>, <span> (سطري inline)، <div> (كتلي block)، <pre>, <code>، التعليقات <!-- ... -->.\n" +
            "- الروابط والوسائط: <a href=\"...\" target=\"_blank\">، mailto:، #id، <img src=\"...\" alt=\"...\">، <audio>, <video>, <figure>, <figcaption>، المسارات النسبية (./, ../) والمطلقة.\n" +
            "- القوائم والجداول: <ul>, <ol> (start/type), <li>, <dl>/<dt>/<dd>, <table>, <thead>, <tbody>, <tfoot>, <tr>, <th>, <td>, colspan, rowspan.\n" +
            "- الوسوم الدلالية (Semantic): <header>, <nav>, <main>, <section>, <article>, <aside>, <footer>.\n" +
            "- النماذج (Forms): <form action method=\"GET|POST\">, <label for=\"id\">, <input type=\"text|password|email|number|checkbox|radio|submit|button|reset|date|range|file|hidden\">, name (مشاركة نفس name لأزرار radio), value, placeholder, required, disabled, readonly, checked, min, max, maxlength, <select>/<option>, <textarea>, <button type=\"...\">.\n" +
            "- العناصر الكتلية (div, p, h1-h6, ul, ol, li, table, form, section) مقابل السطرية (span, a, img, strong, em, input, label, button). الكيانات: &lt; (<), &gt; (>), &amp; (&), &quot; (\"), &nbsp;.\n" +
            "\n[CSS]\n" +
            "- الصيغة والتعليقات: selector { property: value; }، التعليقات /* ... */.\n" +
            "- المحددات والأولوية (Specificity): * (0)، عنصر/عنصر زائف (1)، class/attribute/pseudo-class مثل :hover (10)، #id (100)، inline style (1000)، ثم !important تتغلب على الجميع. عند تساوي الأولوية يُطبّق التعريف الأخير (Cascade).\n" +
            "- المجمّعات (Combinators): A B (نسل)، A > B (ابن مباشر)، A + B (شقيق مباشر)، A ~ B (جميع الأشقاء اللاحقين)، A, B (تجميع).\n" +
            "- نموذج الصندوق (Box Model): content → padding → border → margin.\n" +
            "  * box-sizing: content-box (افتراضي): العرض الكلي = width + padding يمين/يسار + border يمين/يسار.\n" +
            "  * box-sizing: border-box: العرض الكلي يساوي width (padding وborder داخله).\n" +
            "  * الاختصار الرباعي (أعلى، يمين، أسفل، يسار — مع عقارب الساعة)، الثلاثي (أعلى، يمين/يسار، أسفل)، الثنائي (أعلى/أسفل، يمين/يسار)، الأحادي (الجميع). انهيار الهوامش العمودية (margin collapse).\n" +
            "- الوحدات والألوان: px, %, em (حجم خط الأب)، rem (حجم خط html الجذر)، vw, vh؛ #RGB/#RRGGBB, rgb/rgba, hsl.\n" +
            "- العرض والتموضع: display (block, inline لا يقبل width/height أو margin عمودي, inline-block, none يزيل من التدفق) مقابل visibility: hidden (يخفي مع إبقاء المساحة). position: static, relative, absolute (نسبة لأقرب سلف متموضع)، fixed (نسبة لنافذة العرض)، sticky، و z-index.\n" +
            "- Flexbox و Grid:\n" +
            "  * Flex: flex-direction (row/column), justify-content (المحور الرئيسي), align-items (المحور المتقاطع), flex-wrap, gap, flex-grow/shrink/basis, order.\n" +
            "  * Grid: grid-template-columns/rows, وحدة fr, repeat(), gap, grid-column/row (span).\n" +
            "- الخطوط والخلفيات والتأثيرات: font-size/weight (400 normal, 700 bold)/family, line-height, text-align/decoration/transform, background-color/image/size (cover/contain)/position/repeat, border, border-radius, box-shadow, opacity, overflow (visible/hidden/scroll/auto), transition, @media.\n" +
            "--- نهاية المرجع ---"
}
