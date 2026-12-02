// Language names are not translated because we want them to be the same always, regardless of the current language.
// *** IMPORTANT *** Add new languages here (and the matching messages/<locale>.json).
export const localeData = {
  cs: "Čeština",
  da: "Dansk",
  de: "Deutsch",
  en: "English",
  es: "Español",
  fr: "Français",
  hu: "Magyar",
  it: "Italiano",
  "nb-NO": "Norwegian Bokmål", // Needs to be in format nb-NO instead of nb_NO for next-intl to recognize it
  nl: "Nederlands",
  sl: "Slovenščina",
  sv: "Svenska",
  ta: "தமிழ்",
};

export const locales = Object.keys(localeData);
