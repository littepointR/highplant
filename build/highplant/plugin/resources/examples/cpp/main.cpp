#include <iostream>

int add(int left, int right) {
  return left + right;
}

int main() {
  int answer = add(20, 22);
  std::cout << "Hello from highplant! " << answer << '\n';
  return answer == 42 ? 0 : 1;
}
