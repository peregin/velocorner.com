import { Image } from "@chakra-ui/react";

export const isWinterHoliday = (date: Date) => {
  const month = date.getMonth();
  const day = date.getDate();
  return (month === 11 && day >= 16) || (month === 0 && day <= 6);
};

const Banner = () => {
  if (!isWinterHoliday(new Date())) return null;

  return (
    <Image
      w="full"
      objectFit="cover"
      borderRadius="28px"
      src="/images/background/new-year.webp"
      alt="Winter holidays"
    />
  );
};

export default Banner;
