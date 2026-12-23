import { getAST, parseJSObject, SourceType } from "@shared/ast";
import { formatJSObjectCode, mapCursorOffset } from "./formatJSObject";

// The JS object editor indents with tabs. The fixtures below are written with
// 2 spaces per level so they are easy to read. This turns them into tabs.
const tabs = (code: string) =>
  code.replace(/^( {2})+/gm, (indent) => "\t".repeat(indent.length / 2));

const UNFORMATTED = `export default {
myVar1: [],
	myFun1: () => {
console.log('hi');   let sum=0;
for (let i = 1; i<5; i++) { sum += i; }
return   sum
},
// keep this comment
myFun2: async function() {
const a = {x:1,y:2}
return a
}
}`;

const FORMATTED = tabs(`export default {
  myVar1: [],
  myFun1: () => {
    console.log("hi");
    let sum = 0;
    for (let i = 1; i < 5; i++) {
      sum += i;
    }
    return sum;
  },
  // keep this comment
  myFun2: async function () {
    const a = { x: 1, y: 2 };
    return a;
  },
};`);

const select = (code: string, from: string, to: string) => ({
  start: code.indexOf(from),
  end: code.indexOf(to) + to.length,
});

// Builds a JS object with one unformatted function per line.
const buildLargeCode = (functionCount: number) => {
  const functions = [];

  for (let i = 0; i < functionCount; i++) {
    functions.push(
      `fn${i}: async (a,b) => { const x = await Api1.run({id:a}); if(x.length>0){ return x.map(r=>r.id+b) } return [] }`,
    );
  }

  return `export default {\n${functions.join(",\n")}\n}`;
};

// Returns the syntax tree of the code without positions and raw text, so two
// trees are equal when the two codes mean the same.
const getMeaning = (code: string) =>
  JSON.parse(
    JSON.stringify(
      getAST(code, { sourceType: SourceType.module }),
      (key, value) =>
        ["start", "end", "loc", "range", "raw"].includes(key)
          ? undefined
          : value,
    ),
  );

describe("formatJSObjectCode", () => {
  describe("without a selection", () => {
    it("formats all the code and indents with tabs", async () => {
      const result = await formatJSObjectCode({
        code: UNFORMATTED,
        cursorOffset: 0,
      });

      expect(result.code).toBe(FORMATTED);
    });

    it("leaves formatted code as it is", async () => {
      const result = await formatJSObjectCode({
        code: FORMATTED,
        cursorOffset: 0,
      });

      expect(result.code).toBe(FORMATTED);
    });

    it("keeps a last line break only when the code had one", async () => {
      const result = await formatJSObjectCode({
        code: UNFORMATTED + "\n",
        cursorOffset: 0,
      });

      expect(result.code).toBe(FORMATTED + "\n");
    });

    it("returns code that the JS object parser accepts", async () => {
      const before = parseJSObject(UNFORMATTED);
      const result = await formatJSObjectCode({
        code: UNFORMATTED,
        cursorOffset: 0,
      });
      const after = parseJSObject(result.code);

      expect(after.success).toBe(true);
      expect(after.parsedObject.map((property) => property.key)).toEqual(
        before.parsedObject.map((property) => property.key),
      );
    });

    it("throws an error with the line of a syntax error", async () => {
      const code = "export default {\n  myFun1: () => { return 1 \n}";

      await expect(
        formatJSObjectCode({ code, cursorOffset: 0 }),
      ).rejects.toMatchObject({
        name: "SyntaxError",
        loc: { start: { line: 3 } },
      });
    });

    // Prettier's own cursor tracking took 27 seconds on code of this size.
    it.each([
      ["at the start", () => 0],
      ["at the end", (code: string) => code.length],
      ["between two functions", (code: string) => code.indexOf(",\nfn50") + 2],
    ])(
      "formats a large JS object quickly with the cursor %s",
      async (_, getCursorOffset) => {
        const code = buildLargeCode(200);
        const startedAt = Date.now();
        const result = await formatJSObjectCode({
          code,
          cursorOffset: getCursorOffset(code),
        });

        expect(result.code).toContain("\tfn199: async (a, b) => {");
        expect(Date.now() - startedAt).toBeLessThan(2000);
      },
    );
  });

  describe("cursor", () => {
    const format = async (cursorOffset: number) =>
      formatJSObjectCode({ code: UNFORMATTED, cursorOffset });

    it("stays inside the same word", async () => {
      const result = await format(UNFORMATTED.indexOf("sum += i") + 2);

      expect(result.cursorOffset).toBe(FORMATTED.indexOf("sum += i") + 2);
    });

    it("stays before the first word of its line", async () => {
      const result = await format(UNFORMATTED.indexOf("return a"));

      expect(result.cursorOffset).toBe(FORMATTED.indexOf("return a"));
    });

    it("stays after the same punctuation", async () => {
      const result = await format(
        UNFORMATTED.indexOf("myVar1: [],") + "myVar1: [],".length,
      );

      expect(result.cursorOffset).toBe(
        FORMATTED.indexOf("myVar1: [],") + "myVar1: [],".length,
      );
    });

    it("stays at the start of the code", async () => {
      expect((await format(0)).cursorOffset).toBe(0);
    });

    it("stays at the end of the code", async () => {
      const result = await format(UNFORMATTED.length);

      expect(result.cursorOffset).toBe(FORMATTED.length);
    });

    it("never leaves the code", () => {
      expect(mapCursorOffset("a", "", 1)).toBe(0);
      expect(mapCursorOffset("ab", "ab", -5)).toBe(0);
      expect(mapCursorOffset("ab", "ab", 99)).toBe(2);
    });
  });

  describe("with a selection", () => {
    it("formats only the selected statements", async () => {
      const result = await formatJSObjectCode({
        code: UNFORMATTED,
        cursorOffset: 0,
        selection: select(UNFORMATTED, "for (let", "sum += i; }"),
      });

      expect(result.code).toBe(
        UNFORMATTED.replace(
          "for (let i = 1; i<5; i++) { sum += i; }",
          "for (let i = 1; i < 5; i++) {\n\tsum += i;\n}",
        ),
      );
    });

    it("formats only the function that is selected in full", async () => {
      const result = await formatJSObjectCode({
        code: UNFORMATTED,
        cursorOffset: 0,
        selection: select(UNFORMATTED, "myFun2", "return a\n}"),
      });

      expect(result.code).toBe(`export default {
myVar1: [],
	myFun1: () => {
console.log('hi');   let sum=0;
for (let i = 1; i<5; i++) { sum += i; }
return   sum
},
// keep this comment
	myFun2: async function () {
		const a = { x: 1, y: 2 };
		return a;
	}
}`);
    });

    it("formats every property that the selection touches", async () => {
      const result = await formatJSObjectCode({
        code: UNFORMATTED,
        cursorOffset: 0,
        selection: select(UNFORMATTED, "myVar1", "console.log"),
      });

      expect(result.code).toBe(`export default {
	myVar1: [],
	myFun1: () => {
		console.log("hi");
		let sum = 0;
		for (let i = 1; i < 5; i++) {
			sum += i;
		}
		return sum;
	},
// keep this comment
myFun2: async function() {
const a = {x:1,y:2}
return a
}
}`);
    });

    it("keeps the indent of a property that shares its line", async () => {
      const code = `export default {
  a: 1, b:   () => {return 2},
}`;
      const result = await formatJSObjectCode({
        code,
        cursorOffset: 0,
        selection: select(code, "b:", "2}"),
      });

      expect(result.code).toBe(`export default {
  a: 1, b: () => {
		return 2;
	},
}`);
    });

    // Prettier's own range format throws on this selection, though the code
    // is valid.
    it("formats both functions when the selection starts in one and ends in the next", async () => {
      const result = await formatJSObjectCode({
        code: UNFORMATTED,
        cursorOffset: 0,
        selection: select(UNFORMATTED, "return   sum", "const a"),
      });

      expect(result.code).toBe(`export default {
myVar1: [],
	myFun1: () => {
		console.log("hi");
		let sum = 0;
		for (let i = 1; i < 5; i++) {
			sum += i;
		}
		return sum;
	},
// keep this comment
	myFun2: async function () {
		const a = { x: 1, y: 2 };
		return a;
	}
}`);
    });

    it("formats a selected statement that Prettier cannot format alone", async () => {
      const code = `export default {
*gen() {
yield   1;
return 2
},
other: 1
}`;
      const result = await formatJSObjectCode({
        code,
        cursorOffset: 0,
        selection: select(code, "yield", "1;"),
      });

      expect(result.code).toContain("\t\tyield 1;");
      expect(result.code).toContain("\nother: 1\n}");
    });

    it("changes nothing when the selection touches no property", async () => {
      const result = await formatJSObjectCode({
        code: UNFORMATTED,
        cursorOffset: 0,
        selection: select(UNFORMATTED, "// keep", "this comment"),
      });

      expect(result.code).toBe(UNFORMATTED);
    });

    it("formats all the code when the selection is only white space", async () => {
      const start = UNFORMATTED.indexOf("\n\t");
      const result = await formatJSObjectCode({
        code: UNFORMATTED,
        cursorOffset: 0,
        selection: { start, end: start + 2 },
      });

      expect(result.code).toBe(FORMATTED);
    });

    it("keeps the meaning of getters, computed keys, spread and comments", async () => {
      const code = `const base = {z:0}
export default {
...base,
get total() { return this.a+1 },
// a comment between properties
["computed"+1]: function(){ return 'x' },
'quoted-key': 2, async *gen() { yield 1 },
a: 1
}`;

      for (const [from, to] of [
        ["...base", "this.a+1 }"],
        ["get total", "'x' }"],
        ["'quoted-key'", "a: 1"],
        ["...base", "a: 1"],
      ]) {
        const result = await formatJSObjectCode({
          code,
          cursorOffset: 0,
          selection: select(code, from, to),
        });

        expect(result.code).not.toBe(code);
        expect(getMeaning(result.code)).toEqual(getMeaning(code));
        expect(result.code).toContain("// a comment between properties");
      }
    });

    it("throws on a syntax error", async () => {
      const code = "export default {\n  myFun1: () => { return 1 \n}";

      await expect(
        formatJSObjectCode({
          code,
          cursorOffset: 0,
          selection: { start: 20, end: 30 },
        }),
      ).rejects.toMatchObject({ name: "SyntaxError" });
    });
  });
});
