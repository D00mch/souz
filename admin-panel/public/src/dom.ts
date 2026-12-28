export function element<T extends Element = HTMLElement>(selector:string, root:ParentNode = document) {
  const match = root.querySelector<T>(selector);
  if (!match) throw new Error("Missing panel element " + selector);
  return match;
}

export function cloneRow(template:HTMLTemplateElement) {
  const row = template.content.firstElementChild?.cloneNode(true);
  if (!(row instanceof HTMLElement)) throw new Error("Invalid template " + template.id);
  return row;
}
