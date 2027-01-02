// A tab on the page of a tenant in the system portal.
export async function mount(element, context) {
  const { tenants } = await context.api("/overview");
  const tenant = tenants.find((t) => t.id === context.tenant.id);
  const text = document.createElement("p");
  text.textContent = `This tenant has ${tenant ? tenant.items : 0} sample items.`;
  element.append(text);
}
